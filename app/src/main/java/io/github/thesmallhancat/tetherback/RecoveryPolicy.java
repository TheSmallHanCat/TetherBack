package io.github.thesmallhancat.tetherback;

import java.util.ArrayDeque;

/** Session deadlines and bounded recovery decisions, driven by a monotonic clock. */
final class RecoveryPolicy {
    private static final long ATTEMPT_WINDOW = 10 * 60_000L;
    private static final long WAIT_LIMIT = 2 * 60_000L;
    private final ArrayDeque<Long> attempts = new ArrayDeque<>();
    private long deadline;
    private long waitingSince = -1;
    private long nextAttempt;

    void begin(long now, int seconds) {
        if (seconds < 60 || seconds > 28800) throw new IllegalArgumentException("运行时长无效");
        deadline = now + seconds * 1000L;
        waitingSince = -1;
        nextAttempt = 0;
        attempts.clear();
    }

    int remainingSeconds(long now) {
        long remaining = deadline - now;
        return remaining <= 0 ? 0 : (int) ((remaining + 999) / 1000);
    }

    long deadlineUptimeSeconds() { return deadline / 1000; }

    boolean hasRestartTime(long now) { return deadline - now >= 60_000L; }

    static boolean interfacesReady(String usb, String usbStates, String hotspotState, String tethered) {
        if (usb == null || usb.isEmpty() || !"UP".equals(hotspotState) || !"1".equals(tethered)) return false;
        for (String entry : usbStates.split(",")) if (entry.equals(usb + ":UP")) return true;
        return false;
    }

    boolean waitingExpired(long now) {
        if (waitingSince < 0) waitingSince = now;
        return now - waitingSince >= WAIT_LIMIT;
    }

    boolean exhausted(long now) { prune(now); return attempts.size() >= 3; }
    boolean mayAttempt(long now) { return !exhausted(now) && now >= nextAttempt; }

    void recordAttempt(long now) {
        if (!mayAttempt(now)) throw new IllegalStateException("恢复次数或退避限制");
        attempts.addLast(now);
        long[] delay = {5000, 15000, 30000};
        nextAttempt = now + delay[attempts.size() - 1];
        waitingSince = -1;
    }

    void healthy() { waitingSince = -1; }

    private void prune(long now) {
        while (!attempts.isEmpty() && now - attempts.peekFirst() >= ATTEMPT_WINDOW) attempts.removeFirst();
    }
}
