package io.github.thesmallhancat.tetherback;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded IPv4 validation and loop detection. Contains no Android or network I/O. */
final class PhonePacketGate {
    private static final int MAX_RECENT = 512;
    private static final int MAX_PACKETS_PER_SECOND = 8192;
    private final byte[] source;
    private final Map<Long, SeenPacket> recent = new LinkedHashMap<Long, SeenPacket>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, SeenPacket> entry) {
            return size() > MAX_RECENT;
        }
    };
    private long windowStart = -1;
    private int windowPackets;
    volatile long acceptedPackets;
    volatile long droppedPackets;
    volatile long loopDrops;
    volatile long acceptedBytes;

    private static final class SeenPacket {
        final int ttl;
        final long time;
        SeenPacket(int ttl, long time) { this.ttl = ttl; this.time = time; }
    }

    PhonePacketGate(String address) { source = parseAddress(address); }

    static byte[] parseAddress(String value) {
        if (value == null) throw new IllegalArgumentException("缺少 IPv4 地址");
        String[] pieces = value.split("\\.", -1);
        if (pieces.length != 4) throw new IllegalArgumentException("IPv4 地址无效");
        byte[] result = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (!pieces[i].matches("[0-9]{1,3}")) throw new IllegalArgumentException("IPv4 地址无效");
            int part = Integer.parseInt(pieces[i]);
            if (part > 255) throw new IllegalArgumentException("IPv4 地址无效");
            result[i] = (byte) part;
        }
        return result;
    }

    static String chooseAddress(String usbAddress, String hotspotAddress) {
        String[] candidates = {"10.253.253.1", "172.31.253.1", "192.168.253.1"};
        for (String candidate : candidates) {
            if (!same24(candidate, usbAddress) && !same24(candidate, hotspotAddress)) return candidate;
        }
        throw new IllegalArgumentException("没有可用的手机 VPN 地址");
    }

    private static boolean same24(String left, String right) {
        if (right == null || right.isEmpty()) return false;
        byte[] a = parseAddress(left), b = parseAddress(right);
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }

    int accept(byte[] packet, int count, long nowMillis) {
        if (packet == null || count < 20 || count > packet.length || (packet[0] & 0xf0) != 0x40) {
            droppedPackets++; return 0;
        }
        int header = (packet[0] & 15) * 4;
        int length = ((packet[2] & 255) << 8) | (packet[3] & 255);
        int ttl = packet[8] & 255;
        if (header < 20 || header > count || length != count || length < header || ttl <= 1) {
            droppedPackets++; return 0;
        }
        for (int i = 0; i < 4; i++) {
            if (packet[12 + i] != source[i]) { droppedPackets++; return 0; }
        }
        int firstDestination = packet[16] & 255;
        if (firstDestination == 0 || firstDestination == 127 || firstDestination >= 224) {
            droppedPackets++; return 0;
        }
        boolean local = true;
        for (int i = 0; i < 4; i++) local &= packet[16 + i] == source[i];
        if (local) { droppedPackets++; return 0; }
        int checksum = 0;
        for (int i = 0; i < header; i += 2) {
            checksum += ((packet[i] & 255) << 8) | (packet[i + 1] & 255);
        }
        while ((checksum >>> 16) != 0) checksum = (checksum & 65535) + (checksum >>> 16);
        if (checksum != 65535) { droppedPackets++; return 0; }

        // A routing mistake can send an injected packet back to the TUN. Forwarding
        // decreases TTL; a genuine application retransmission retains its original TTL.
        long fingerprint = 0xcbf29ce484222325L;
        for (int i = 0; i < length; i++) {
            int octet = (i == 8 || i == 10 || i == 11) ? 0 : packet[i] & 255;
            fingerprint = (fingerprint ^ octet) * 0x100000001b3L;
        }
        SeenPacket previous = recent.get(fingerprint);
        if (previous != null && nowMillis >= previous.time && nowMillis - previous.time < 2000
                && ttl < previous.ttl) {
            loopDrops++; droppedPackets++; return 0;
        }
        if (windowStart < 0 || nowMillis < windowStart || nowMillis - windowStart >= 1000) {
            windowStart = nowMillis; windowPackets = 0;
        }
        if (++windowPackets > MAX_PACKETS_PER_SECOND) { droppedPackets++; return 0; }
        recent.put(fingerprint, new SeenPacket(ttl, nowMillis));
        acceptedPackets++;
        acceptedBytes += length;
        return length;
    }
}

