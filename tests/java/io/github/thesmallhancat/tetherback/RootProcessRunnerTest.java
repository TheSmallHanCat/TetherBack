package io.github.thesmallhancat.tetherback;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** JVM regression coverage for bounded root process waits and asynchronous cleanup. */
public final class RootProcessRunnerTest {
    public static void main(String[] args) throws Exception {
        RootProcessRunner runner = new RootProcessRunner();
        String fullOutput = repeat("完整输出\n", 4000);
        RootProcessRunner.Result complete = runner.run(
                () -> new FakeProcess(fullOutput.getBytes("UTF-8"), 7, false, false),
                1000, RootProcessRunner.Kind.READ_ONLY, null);
        check(!complete.timedOut && complete.exitCode == 7, "exit code was not retained");
        check(complete.output.equals(fullOutput), "complete stdout was not captured exactly");
        check(complete.totalBytes == fullOutput.getBytes("UTF-8").length, "stdout byte count was wrong");

        File outputFile = File.createTempFile("root-runner-", ".tmp");
        Files.write(outputFile.toPath(), "FILE_OUTPUT=1\n".getBytes(StandardCharsets.UTF_8));
        RootProcessRunner.Result fileOutput = runner.run(
                () -> new FakeProcess(new byte[0], 0, false, false),
                1000, RootProcessRunner.Kind.READ_ONLY, null, outputFile);
        check(!fileOutput.timedOut && fileOutput.output.contains("FILE_OUTPUT=1"),
                "redirected file output was not retained");
        check(!outputFile.exists(), "redirected output file was not cleaned after snapshot");

        CountDownLatch destroyEntered = new CountDownLatch(1);
        CountDownLatch releaseDestroy = new CountDownLatch(1);
        RootProcessRunner.Result timedOut = runner.run(
                () -> new FakeProcess(new byte[0], 0, true, false, destroyEntered, releaseDestroy,
                        new CountDownLatch(0)),
                60, RootProcessRunner.Kind.DIAGNOSTIC, null);
        check(timedOut.timedOut && timedOut.cleanupPending, "timeout did not return while destroy was blocked");
        check(destroyEntered.await(1, TimeUnit.SECONDS), "cleanup never attempted destroy");
        long began = System.nanoTime();
        RootProcessRunner.Result overlap = runner.run(
                () -> new FakeProcess(new byte[0], 0, false, false),
                1000, RootProcessRunner.Kind.DIAGNOSTIC, null);
        check(overlap.busy && elapsedMillis(began) < 500, "diagnostic cleanup overlap was not bounded");

        RootProcessRunner.Result health = runner.run(
                () -> new FakeProcess("HEALTH=1\n".getBytes("UTF-8"), 0, false, false),
                1000, RootProcessRunner.Kind.HEALTH, null);
        check(!health.timedOut && health.output.contains("HEALTH=1"),
                "health was blocked by stale diagnostic cleanup");
        RootProcessRunner.Result status = runner.run(
                () -> new FakeProcess("STATUS=ACTIVE\n".getBytes("UTF-8"), 0, false, false),
                1000, RootProcessRunner.Kind.STATUS, null);
        check(!status.timedOut && status.output.contains("STATUS=ACTIVE"),
                "status was blocked by stale diagnostic cleanup");
        RootProcessRunner.Result heartbeat = runner.run(
                () -> new FakeProcess("HEARTBEAT=1\n".getBytes("UTF-8"), 0, false, false),
                1000, RootProcessRunner.Kind.HEARTBEAT, null);
        check(!heartbeat.timedOut && heartbeat.output.contains("HEARTBEAT=1"),
                "heartbeat was blocked by stale diagnostic cleanup");
        releaseDestroy.countDown();

        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);
        RootProcessRunner.Result closeBlocked = runner.run(
                () -> new FakeProcess("EXIT=0\n".getBytes("UTF-8"), 0, false, true,
                        new CountDownLatch(0), new CountDownLatch(0), releaseClose, closeEntered),
                60, RootProcessRunner.Kind.READ_ONLY, null);
        check(!closeBlocked.timedOut && closeBlocked.exitCode == 0 && closeBlocked.cleanupPending,
                "blocking close made a completed process look like a timeout");
        check(closeEntered.await(1, TimeUnit.SECONDS), "cleanup never attempted close");
        releaseClose.countDown();

        // A timed-out caller can race with executor startup. Its completion
        // callback must still release the external mutation gate exactly once.
        CountDownLatch cancelledFinished = new CountDownLatch(1);
        AtomicInteger finishedCount = new AtomicInteger();
        File cancelledOutput = File.createTempFile("root-runner-cancelled-", ".tmp");
        runner.run(() -> new FakeProcess(new byte[0], 0, false, false),
                0, RootProcessRunner.Kind.MUTATION, () -> {
                    finishedCount.incrementAndGet();
                    cancelledFinished.countDown();
                }, cancelledOutput);
        check(cancelledFinished.await(1, TimeUnit.SECONDS) && finishedCount.get() == 1,
                "cancelled-before-start mutation did not release its completion callback exactly once");
        check(!cancelledOutput.exists(), "cancelled mutation left its temporary output file behind");

        // The earlier timed-out read is allowed to remain busy until cleanup
        // finishes; only completed calls must survive rapid worker handoff.
        long readReadyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        RootProcessRunner.Result ready;
        do {
            ready = runner.run(() -> new FakeProcess(new byte[0], 0, false, false),
                    1000, RootProcessRunner.Kind.READ_ONLY, null);
            if (ready.busy) Thread.sleep(1);
        } while (ready.busy && System.nanoTime() < readReadyDeadline);
        check(!ready.busy, "read cleanup did not release its lane");

        for (int i = 0; i < 20; i++) {
            RootProcessRunner.Result quick = runner.run(
                    () -> new FakeProcess("QUICK=1\n".getBytes("UTF-8"), 0, false, false),
                    1000, RootProcessRunner.Kind.READ_ONLY, null);
            check(!quick.busy && quick.output.contains("QUICK=1"),
                    "completed same-lane call was rejected during worker handoff");
        }
        System.out.println("PASS: bounded wait, full stdout/exit retention, blocked destroy/close isolation, cleanup overlap bound");
    }

    private static long elapsedMillis(long began) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++) result.append(value);
        return result.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FakeProcess extends Process {
        private final InputStream input;
        private final OutputStream output = new ByteArrayOutputStream();
        private final int exitCode;
        private final boolean neverExits;
        private final boolean closeBlocks;
        private final CountDownLatch destroyEntered;
        private final CountDownLatch releaseDestroy;
        private final CountDownLatch releaseClose;
        private final CountDownLatch closeEntered;

        FakeProcess(byte[] stdout, int code, boolean timeout, boolean blockClose) {
            this(stdout, code, timeout, blockClose, new CountDownLatch(0), new CountDownLatch(0),
                    new CountDownLatch(0), new CountDownLatch(0));
        }

        FakeProcess(byte[] stdout, int code, boolean timeout, boolean blockClose,
                CountDownLatch destroyStarted, CountDownLatch releaseDestroy, CountDownLatch unused) {
            this(stdout, code, timeout, blockClose, destroyStarted, releaseDestroy, unused, new CountDownLatch(0));
        }

        FakeProcess(byte[] stdout, int code, boolean timeout, boolean blockClose,
                CountDownLatch destroyStarted, CountDownLatch releaseDestroy,
                CountDownLatch releaseClose, CountDownLatch closeStarted) {
            input = blockClose ? new BlockingCloseInputStream(stdout, releaseClose, closeStarted)
                    : new ByteArrayInputStream(stdout);
            exitCode = code;
            neverExits = timeout;
            closeBlocks = blockClose;
            destroyEntered = destroyStarted;
            this.releaseDestroy = releaseDestroy;
            this.releaseClose = releaseClose;
            closeEntered = closeStarted;
        }

        @Override public OutputStream getOutputStream() { return output; }
        @Override public InputStream getInputStream() { return input; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() throws InterruptedException { return exitCode; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (neverExits) {
                unit.sleep(timeout);
                return false;
            }
            return true;
        }
        @Override public int exitValue() { return exitCode; }
        @Override public void destroy() {}
        @Override public Process destroyForcibly() {
            destroyEntered.countDown();
            awaitUninterruptibly(releaseDestroy);
            return this;
        }

        private static void awaitUninterruptibly(CountDownLatch latch) {
            boolean interrupted = false;
            while (true) {
                try {
                    latch.await();
                    if (interrupted) Thread.currentThread().interrupt();
                    return;
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
        }
    }

    private static final class BlockingCloseInputStream extends ByteArrayInputStream {
        private final CountDownLatch release;
        private final CountDownLatch entered;

        BlockingCloseInputStream(byte[] bytes, CountDownLatch release, CountDownLatch entered) {
            super(bytes);
            this.release = release;
            this.entered = entered;
        }

        @Override public void close() throws IOException {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    if (interrupted) Thread.currentThread().interrupt();
                    return;
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
        }
    }
}
