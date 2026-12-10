package io.github.thesmallhancat.tetherback;

import java.util.Arrays;

public final class TlsClientHelloSegmenterTest {
    private static int word(byte[] p, int n) { return (p[n] & 255) * 256 + (p[n + 1] & 255); }
    private static void putWord(byte[] p, int n, int value) { p[n] = (byte) (value >>> 8); p[n + 1] = (byte) value; }
    private static long sequence(byte[] p, int n) {
        return ((p[n] & 255L) << 24) | ((p[n + 1] & 255L) << 16)
                | ((p[n + 2] & 255L) << 8) | (p[n + 3] & 255L);
    }
    private static long sum(byte[] p, int start, int count) {
        long value = 0;
        for (int i = 0; i < count; i++) value += (p[start + i] & 255L) << ((i & 1) == 0 ? 8 : 0);
        return value;
    }
    private static int fold(long value) {
        while (value > 65535) value = (value & 65535) + (value >>> 16);
        return (int) value;
    }
    private static void repair(byte[] p) {
        int ip = (p[0] & 15) * 4;
        putWord(p, 10, 0); putWord(p, 10, ~fold(sum(p, 0, ip)));
        putWord(p, ip + 16, 0);
        putWord(p, ip + 16, ~fold(sum(p, 12, 8) + 6 + p.length - ip + sum(p, ip, p.length - ip)));
    }
    private static byte[] packet(boolean options, int payloadLength, long sequence) {
        int ip = options ? 24 : 20, tcp = options ? 32 : 20, offset = ip + tcp;
        byte[] p = new byte[offset + payloadLength];
        p[0] = (byte) (0x40 | ip / 4); putWord(p, 2, p.length);
        putWord(p, 4, 0x1234); putWord(p, 6, 0x4000); p[8] = 64; p[9] = 6;
        p[12] = 10; p[13] = (byte) 253; p[14] = (byte) 253; p[15] = 1;
        p[16] = 1; p[17] = 1; p[18] = 1; p[19] = 1;
        putWord(p, ip, 45678); putWord(p, ip + 2, 443);
        for (int i = 0; i < 4; i++) p[ip + 4 + i] = (byte) (sequence >>> (24 - i * 8));
        p[ip + 12] = (byte) (tcp / 4 << 4); p[ip + 13] = (byte) 0x98; putWord(p, ip + 14, 65535);
        if (options) {
            Arrays.fill(p, 20, ip, (byte) 1);
            byte[] timestamps = {1, 1, 8, 10, 0, 1, 2, 3, 4, 5, 6, 7};
            System.arraycopy(timestamps, 0, p, ip + 20, timestamps.length);
        }
        for (int i = 0; i < payloadLength; i++) p[offset + i] = (byte) (17 * i);
        p[offset] = 22; p[offset + 1] = 3; p[offset + 2] = 1;
        putWord(p, offset + 3, payloadLength - 5); p[offset + 5] = 1;
        int hello = payloadLength - 9;
        p[offset + 6] = (byte) (hello >>> 16); p[offset + 7] = (byte) (hello >>> 8); p[offset + 8] = (byte) hello;
        p[offset + 9] = 3; p[offset + 10] = 3;
        repair(p);
        return p;
    }
    private static void validate(byte[] p) {
        int ip = (p[0] & 15) * 4;
        assert word(p, 2) == p.length;
        assert fold(sum(p, 0, ip)) == 65535 : "invalid IPv4 checksum";
        assert fold(sum(p, 12, 8) + 6 + p.length - ip + sum(p, ip, p.length - ip)) == 65535
                : "invalid TCP pseudo-header checksum";
        assert new PhonePacketGate("10.253.253.1").accept(p, p.length, 0) == p.length;
    }
    private static void check(boolean options, int payloadLength, long seq, boolean partialChecksum) {
        byte[] p = packet(options, payloadLength, seq);
        int ip = (p[0] & 15) * 4, tcp = (p[ip + 12] & 255) / 16 * 4, offset = ip + tcp;
        if (partialChecksum) putWord(p, ip + 16, 0);
        byte[] before = p.clone();
        TlsClientHelloSegmenter.Segments result = TlsClientHelloSegmenter.split(p, p.length);
        assert result != null;
        assert Arrays.equals(p, before) : "input mutated";
        validate(result.first); validate(result.second);
        assert result.first.length == offset + 100;
        assert result.second.length == offset + payloadLength - 100;
        assert sequence(result.first, ip + 4) == seq;
        assert sequence(result.second, ip + 4) == ((seq + 100) & 0xffffffffL);
        assert (result.first[ip + 13] & 255) == 0x90 : "PUSH duplicated";
        assert (result.second[ip + 13] & 255) == 0x18 : "CWR duplicated";
        assert Arrays.equals(Arrays.copyOfRange(p, 12, 20), Arrays.copyOfRange(result.second, 12, 20));
        assert word(result.first, ip) == 45678 && word(result.second, ip + 2) == 443;
        assert Arrays.equals(Arrays.copyOfRange(p, 20, ip), Arrays.copyOfRange(result.second, 20, ip));
        assert Arrays.equals(Arrays.copyOfRange(p, ip + 20, offset), Arrays.copyOfRange(result.second, ip + 20, offset));
        byte[] reassembled = new byte[payloadLength];
        System.arraycopy(result.first, offset, reassembled, 0, 100);
        System.arraycopy(result.second, offset, reassembled, 100, payloadLength - 100);
        assert Arrays.equals(reassembled, Arrays.copyOfRange(p, offset, p.length)) : "TLS byte stream changed";
    }
    private static void unchanged(byte[] p) {
        byte[] before = p.clone();
        assert TlsClientHelloSegmenter.split(p, p.length) == null;
        assert Arrays.equals(p, before);
    }
    private static byte[] optionPacket(int kind, int size) {
        byte[] original = packet(false, 253, 10);
        int extra = (size + 3) & ~3;
        byte[] p = new byte[original.length + extra];
        System.arraycopy(original, 0, p, 0, 40);
        System.arraycopy(original, 40, p, 40 + extra, 253);
        p[32] = (byte) ((20 + extra) / 4 << 4);
        p[40] = (byte) kind; p[41] = (byte) size;
        putWord(p, 2, p.length); repair(p);
        return p;
    }
    public static void main(String[] args) {
        check(false, 253, 12345L, false);
        check(true, 517, 0xfffffff0L, false);
        check(true, 1301, 0L, true);
        unchanged(packet(false, 100, 10));
        for (int flags : new int[]{0x12, 0x11, 0x14, 0x30, 0x08}) {
            byte[] p = packet(false, 253, 10); p[33] = (byte) flags; unchanged(p);
        }
        for (int fragment : new int[]{0, 0x6000, 0x4001}) {
            byte[] p = packet(false, 253, 10); putWord(p, 6, fragment); unchanged(p);
        }
        unchanged(optionPacket(19, 18)); // TCP MD5
        unchanged(optionPacket(29, 8));  // TCP AO
        unchanged(optionPacket(30, 12)); // MPTCP
        byte[] malformedOption = optionPacket(8, 10); malformedOption[41] = 1; unchanged(malformedOption);
        malformedOption = optionPacket(8, 10); malformedOption[41] = (byte) 255; unchanged(malformedOption);
        byte[] p = packet(false, 253, 10); p[9] = 17; unchanged(p);
        p = packet(false, 253, 10); p[40] = 23; unchanged(p); // encrypted application data
        p = packet(false, 253, 10); p[45] = 2; unchanged(p); // ServerHello
        p = packet(false, 253, 10); p[46] = 1; unchanged(p); // invalid handshake size
        p = packet(false, 253, 10); p[50] = 5; unchanged(p); // invalid hello version
        p = packet(false, 253, 10); p[0] = 0x4f; unchanged(p);
        p = packet(false, 253, 10); p[32] = 0; unchanged(p);
        assert TlsClientHelloSegmenter.split(null, 0) == null;
        assert TlsClientHelloSegmenter.split(new byte[39], 39) == null;
        p = packet(false, 253, 10);
        assert TlsClientHelloSegmenter.split(p, p.length - 1) == null;
        System.out.println("PASS: TLS stream preserved, TCP/IP checksums, sequence wrap, options, flags, offload checksum and exclusions");
    }
}
