package io.github.thesmallhancat.tetherback;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;

/** A bounded DNS transport probe through this app's VPN; no external HTTP service. */
final class DnsPathProbe {
    private static final SecureRandom RANDOM = new SecureRandom();

    interface SocketPreparer {
        void prepare(DatagramSocket socket) throws Exception;
    }

    static final class Result {
        final boolean reachable;
        final String detail;
        Result(boolean reachable, String detail) { this.reachable = reachable; this.detail = detail; }
    }

    static Result probe(String resolver) { return probe(resolver, 53, 1200); }

    static Result probe(String resolver, int port, int timeoutMillis) {
        return probe(resolver, port, timeoutMillis, socket -> {});
    }

    static Result probe(String resolver, int port, int timeoutMillis, SocketPreparer preparer) {
        try (DatagramSocket socket = new DatagramSocket()) {
            // The VPN owner must explicitly select its VPN Network for this
            // probe; its ordinary socket routing can use the underlying path.
            preparer.prepare(socket);
            InetAddress peer = InetAddress.getByAddress(PhonePacketGate.parseAddress(resolver));
            socket.connect(new InetSocketAddress(peer, port));
            socket.setSoTimeout(timeoutMillis);
            int id = RANDOM.nextInt(65536);
            byte[] query = {(byte) (id >>> 8), (byte) id, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
                    7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1};
            socket.send(new DatagramPacket(query, query.length));
            byte[] data = new byte[512];
            for (int attempt = 0; attempt < 2; attempt++) {
                DatagramPacket reply = new DatagramPacket(data, data.length);
                socket.receive(reply);
                if (reply.getLength() >= 12 && (data[0] & 255) == (id >>> 8)
                        && (data[1] & 255) == (id & 255) && (data[2] & 128) != 0) {
                    // Even REFUSED proves the configured resolver replied; it must not
                    // be misreported as a USB outage or as successful name resolution.
                    return new Result(true, "DNS_TRANSPORT=REPLIED\nDNS_RCODE=" + (data[3] & 15));
                }
            }
            return new Result(false, "DNS_TRANSPORT=INVALID_REPLY");
        } catch (Exception error) {
            return new Result(false, "DNS_TRANSPORT=UNAVAILABLE\nDNS_TRANSPORT_ERROR="
                    + error.getClass().getSimpleName());
        }
    }
}
