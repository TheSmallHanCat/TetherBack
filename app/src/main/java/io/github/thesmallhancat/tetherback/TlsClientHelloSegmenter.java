package io.github.thesmallhancat.tetherback;

import java.util.Arrays;

/** Re-segments an IPv4 TCP ClientHello without changing its TLS byte stream. */
final class TlsClientHelloSegmenter {
    static final int PREFIX_BYTES = 100;

    static final class Segments {
        final byte[] first;
        final byte[] second;
        Segments(byte[] first, byte[] second) { this.first = first; this.second = second; }
    }

    // The caller first validates the original IPv4 packet with PhonePacketGate.
    static Segments split(byte[] packet, int length) {
        if (packet == null || length < 40 || length > packet.length || (packet[0] & 0xf0) != 0x40
                || word(packet, 2) != length || packet[9] != 6) return null;
        int ipHeader = (packet[0] & 15) * 4;
        if (ipHeader < 20 || ipHeader + 20 > length) return null;
        int fragments = word(packet, 6);
        // DF packets need no new fragmentation identity; fragmented traffic is
        // left intact, including first fragments which may contain a TCP header.
        if ((fragments & 0x4000) == 0 || (fragments & 0x3fff) != 0) return null;
        int tcpHeader = ((packet[ipHeader + 12] & 0xf0) >>> 4) * 4;
        int payload = ipHeader + tcpHeader;
        if (tcpHeader < 20 || payload > length || length - payload <= PREFIX_BYTES) return null;
        int flags = packet[ipHeader + 13] & 255;
        if ((flags & 0x10) == 0 || (flags & 0x27) != 0) return null; // ACK; no SYN/FIN/RST/URG.
        for (int option = ipHeader + 20; option < payload;) {
            int kind = packet[option] & 255;
            if (kind == 0) break;
            if (kind == 1) { option++; continue; }
            if (option + 1 >= payload) return null;
            int size = packet[option + 1] & 255;
            if (size < 2 || option + size > payload) return null;
            // Authentication and multipath mappings cannot be copied unchanged
            // when changing TCP sequence boundaries.
            if (kind == 19 || kind == 29 || kind == 30) return null;
            option += size;
        }
        if (packet[payload] != 22 || packet[payload + 1] != 3
                || packet[payload + 2] < 1 || packet[payload + 2] > 3
                || packet[payload + 5] != 1 || packet[payload + 9] != 3
                || packet[payload + 10] < 1 || packet[payload + 10] > 3) return null;
        int helloLength = ((packet[payload + 6] & 255) << 16)
                | ((packet[payload + 7] & 255) << 8) | (packet[payload + 8] & 255);
        if (helloLength < 34 || word(packet, payload + 3) != helloLength + 4) return null;

        byte[] first = Arrays.copyOf(packet, payload + PREFIX_BYTES);
        byte[] second = new byte[length - PREFIX_BYTES];
        System.arraycopy(packet, 0, second, 0, payload);
        System.arraycopy(packet, payload + PREFIX_BYTES, second, payload, length - payload - PREFIX_BYTES);
        first[ipHeader + 13] = (byte) (flags & ~0x08); // PUSH belongs to the final byte.
        second[ipHeader + 13] = (byte) (flags & ~0x80); // CWR belongs to the first segment.
        long sequence = ((packet[ipHeader + 4] & 255L) << 24)
                | ((packet[ipHeader + 5] & 255L) << 16)
                | ((packet[ipHeader + 6] & 255L) << 8) | (packet[ipHeader + 7] & 255L);
        sequence = (sequence + PREFIX_BYTES) & 0xffffffffL;
        for (int i = 0; i < 4; i++) second[ipHeader + 4 + i] = (byte) (sequence >>> (24 - i * 8));
        repairChecksums(first, ipHeader);
        repairChecksums(second, ipHeader);
        return new Segments(first, second);
    }

    private static int word(byte[] packet, int offset) {
        return ((packet[offset] & 255) << 8) | (packet[offset + 1] & 255);
    }

    private static int sum(byte[] packet, int offset, int count) {
        int result = 0;
        int end = offset + count;
        for (int i = offset; i < end; i += 2) {
            result += (packet[i] & 255) << 8;
            if (i + 1 < end) result += packet[i + 1] & 255;
        }
        return result;
    }

    private static void checksum(byte[] packet, int offset, int value) {
        while ((value >>> 16) != 0) value = (value & 65535) + (value >>> 16);
        value = (~value) & 65535;
        packet[offset] = (byte) (value >>> 8);
        packet[offset + 1] = (byte) value;
    }

    private static void repairChecksums(byte[] packet, int ipHeader) {
        packet[2] = (byte) (packet.length >>> 8); packet[3] = (byte) packet.length;
        packet[10] = 0; packet[11] = 0;
        checksum(packet, 10, sum(packet, 0, ipHeader));
        packet[ipHeader + 16] = 0; packet[ipHeader + 17] = 0;
        int tcpLength = packet.length - ipHeader;
        checksum(packet, ipHeader + 16, sum(packet, 12, 8) + 6 + tcpLength
                + sum(packet, ipHeader, tcpLength));
    }

    private TlsClientHelloSegmenter() {}
}
