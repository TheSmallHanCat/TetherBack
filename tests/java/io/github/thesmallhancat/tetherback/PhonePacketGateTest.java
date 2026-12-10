package io.github.thesmallhancat.tetherback;

import java.util.Arrays;

public final class PhonePacketGateTest {
    private static final String VPN = "10.253.253.1";

    private static byte[] packet(String source, String destination, int ttl, int fragment) {
        byte[] result = new byte[28];
        result[0] = 0x45;
        result[3] = 28;
        result[5] = 7;
        result[6] = (byte) (fragment >>> 8);
        result[7] = (byte) fragment;
        result[8] = (byte) ttl;
        result[9] = 17;
        for (int side = 0; side < 2; side++) {
            String[] pieces = (side == 0 ? source : destination).split("\\.");
            for (int i = 0; i < 4; i++) result[12 + side * 4 + i] = (byte) Integer.parseInt(pieces[i]);
        }
        result[20] = 0x30;
        result[21] = 0x39;
        result[23] = 53;
        result[25] = 8;
        checksum(result);
        return result;
    }

    private static void checksum(byte[] packet) {
        packet[10] = 0; packet[11] = 0;
        int sum = 0;
        for (int i = 0; i < 20; i += 2) sum += (packet[i] & 255) * 256 + (packet[i + 1] & 255);
        while (sum > 65535) sum = (sum & 65535) + (sum >>> 16);
        sum = (~sum) & 65535;
        packet[10] = (byte) (sum >>> 8); packet[11] = (byte) sum;
    }

    public static void main(String[] args) {
        PhonePacketGate gate = new PhonePacketGate(VPN);
        byte[] original = packet(VPN, "1.1.1.1", 64, 0);
        byte[] unchanged = original.clone();
        assert gate.accept(original, original.length, 0) == 28 : "valid UDP packet rejected";
        assert Arrays.equals(original, unchanged) : "gate changed packet bytes";
        assert gate.accept(original, original.length, 100) == 28 : "legitimate retransmission rejected";
        byte[] loop = packet(VPN, "1.1.1.1", 63, 0);
        assert gate.accept(loop, loop.length, 101) == 0 : "decreasing-TTL routing loop not blocked";
        assert gate.loopDrops == 1;
        assert gate.accept(loop, loop.length, 2100) == 28 : "expired loop entry rejected fresh traffic";

        byte[] ipv6 = new byte[40]; ipv6[0] = 0x60;
        assert gate.accept(ipv6, ipv6.length, 2200) == 0 : "IPv6 escaped the IPv4 gate";
        assert gate.accept(original, 19, 2200) == 0 : "short packet accepted";
        byte[] truncated = original.clone(); truncated[3] = 29;
        assert gate.accept(truncated, truncated.length, 2200) == 0 : "truncated packet accepted";
        byte[] corrupt = original.clone(); corrupt[10] ^= 1;
        assert gate.accept(corrupt, corrupt.length, 2200) == 0 : "corrupt IPv4 header accepted";
        byte[] wrongSource = packet("10.253.253.2", "1.1.1.1", 64, 0);
        assert gate.accept(wrongSource, wrongSource.length, 2200) == 0 : "unexpected source accepted";
        for (String destination : new String[]{"224.0.0.251", "255.255.255.255", "127.0.0.1", "0.0.0.0", VPN}) {
            byte[] prohibited = packet(VPN, destination, 64, 0);
            assert gate.accept(prohibited, prohibited.length, 2200) == 0 : "prohibited destination accepted";
        }
        byte[] fragment1 = packet(VPN, "8.8.8.8", 64, 0x2000);
        byte[] fragment2 = packet(VPN, "8.8.8.8", 64, 1);
        assert gate.accept(fragment1, fragment1.length, 2300) == 28;
        assert gate.accept(fragment2, fragment2.length, 2300) == 28 : "fragment offset confused with a loop";

        PhonePacketGate rate = new PhonePacketGate(VPN);
        for (int i = 0; i < 8192; i++) assert rate.accept(original, original.length, 3000) == 28;
        assert rate.accept(original, original.length, 3000) == 0 : "packet-rate bound ignored";
        assert rate.accept(original, original.length, 4001) == 28 : "packet-rate window did not reset";
        assert PhonePacketGate.chooseAddress("192.168.137.2", "10.238.212.35").equals(VPN);
        assert PhonePacketGate.chooseAddress("10.253.253.2", "172.31.253.35").equals("192.168.253.1");
        try { PhonePacketGate.parseAddress("1.2.3.256"); throw new AssertionError("invalid address accepted"); }
        catch (IllegalArgumentException expected) {}
        System.out.println("PASS: IPv4 packets unchanged, loops bounded, IPv6/invalid input blocked, fragments, rate limit, address choice");
    }
}
