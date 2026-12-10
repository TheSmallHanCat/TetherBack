package io.github.thesmallhancat.tetherback;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicInteger;

public final class RecoveryAndProbeTest {
    public static void main(String[] args) throws Exception {
        RecoveryPolicy policy = new RecoveryPolicy();
        policy.begin(1000, 7200);
        assert policy.remainingSeconds(1000) == 7200;
        assert policy.deadlineUptimeSeconds() == 7201;
        assert policy.hasRestartTime(7141000) : "exactly sixty seconds rejected";
        assert !policy.hasRestartTime(7141001) : "partial second extended the restart window";
        policy.recordAttempt(2000);
        assert policy.remainingSeconds(2000) == 7199 : "recovery extended the deadline";
        assert policy.deadlineUptimeSeconds() == 7201 : "repair changed the absolute root deadline";
        assert !policy.mayAttempt(6999) : "backoff missing";
        assert policy.mayAttempt(7000);
        policy.recordAttempt(7000);
        assert !policy.mayAttempt(21999);
        policy.recordAttempt(22000);
        assert policy.exhausted(52000) : "unbounded repair attempts";
        assert policy.mayAttempt(622001) : "old attempts never expired";
        policy.healthy();
        assert !policy.waitingExpired(700000);
        assert !policy.waitingExpired(819999);
        assert policy.waitingExpired(820000);
        assert policy.remainingSeconds(7201000) == 0 : "session did not expire";
        try { policy.begin(0, 28801); throw new AssertionError("unbounded runtime accepted"); }
        catch (IllegalArgumentException expected) {}
        assert RecoveryPolicy.interfacesReady("rndis0", "rndis0:UP", "UP", "1");
        assert !RecoveryPolicy.interfacesReady("rndis0", "rndis0:DOWN", "UP", "1") : "DOWN link allowed rebuild";
        assert !RecoveryPolicy.interfacesReady("rndis0", "rndis1:UP", "UP", "1");
        assert !RecoveryPolicy.interfacesReady("rndis0", "rndis0:UP", "DOWN", "1");
        assert !RecoveryPolicy.interfacesReady("rndis0", "rndis0:UP", "UP", "0");

        // Only IPv4 loopback sockets: no Internet traffic or network settings.
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            server.setSoTimeout(2000);
            Thread responder = new Thread(() -> {
                try {
                    byte[] data = new byte[512];
                    DatagramPacket request = new DatagramPacket(data, data.length);
                    server.receive(request);
                    byte[] reply = new byte[12];
                    reply[0] = data[0]; reply[1] = data[1];
                    reply[2] = (byte) 0x81; reply[3] = (byte) 0x85;
                    byte[] incorrect = reply.clone(); incorrect[1] ^= 1;
                    server.send(new DatagramPacket(incorrect, incorrect.length, request.getSocketAddress()));
                    server.send(new DatagramPacket(reply, reply.length, request.getSocketAddress()));
                } catch (Exception error) { throw new AssertionError(error); }
            }, "loopback-dns-test");
            responder.setDaemon(true);
            responder.start();
            AtomicInteger prepared = new AtomicInteger();
            DnsPathProbe.Result result = DnsPathProbe.probe("127.0.0.1", server.getLocalPort(), 500, socket -> {
                assert !socket.isConnected() : "network selected after UDP connect";
                prepared.incrementAndGet();
            });
            assert result.reachable : result.detail;
            assert prepared.get() == 1 : "probe did not select its network exactly once";
            assert result.detail.contains("DNS_RCODE=5") : "DNS refusal confused with transport failure";
            responder.join(1000);
            assert !responder.isAlive() : "test responder leaked";
        }
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            DnsPathProbe.Result result = DnsPathProbe.probe("127.0.0.1", silent.getLocalPort(), 50);
            assert !result.reachable : "silent resolver reported reachable";
        }
        System.out.println("PASS: monotonic deadline, bounded repair/backoff, waiting timeout, DNS ID/rcode/timeout on loopback");
    }
}
