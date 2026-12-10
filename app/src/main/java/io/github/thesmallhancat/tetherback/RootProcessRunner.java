package io.github.thesmallhancat.tetherback;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs root processes without making the caller perform process cleanup. */
final class RootProcessRunner {
    static final int OUTPUT_LIMIT = 96 * 1024;
    private static final AtomicLong THREADS = new AtomicLong();

    enum Kind { MUTATION, DIAGNOSTIC, HEALTH, HEARTBEAT, STATUS, READ_ONLY }

    interface Starter {
        Process start() throws Exception;
    }

    static final class Result {
        final int exitCode;
        final String output;
        final long totalBytes;
        final boolean truncated;
        final boolean readerAlive;
        final boolean timedOut;
        final boolean cleanupPending;
        final boolean busy;
        final boolean interrupted;

        private Result(int code, String text, long bytes, boolean wasTruncated, boolean alive,
                boolean timeout, boolean pending, boolean rejected, boolean wasInterrupted) {
            exitCode = code;
            output = text;
            totalBytes = bytes;
            truncated = wasTruncated;
            readerAlive = alive;
            timedOut = timeout;
            cleanupPending = pending;
            busy = rejected;
            interrupted = wasInterrupted;
        }

        static Result busy() {
            return new Result(-1, "", 0, false, false, false, false, true, false);
        }
    }

    private static final class Invocation {
        volatile Process process;
        volatile Thread reader;
        volatile Outcome outcome;
        volatile boolean cancelled;
        volatile Snapshot fileSnapshot;
        File outputFile;
        final Capture capture = new Capture();
        final Object outputLock = new Object();
    }

    private static final class Outcome {
        final int exitCode;
        final boolean timedOut;

        Outcome(int code, boolean timeout) {
            exitCode = code;
            timedOut = timeout;
        }
    }

    private static final class Capture {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private long total;

        void append(byte[] buffer, int count) {
            synchronized (this) {
                total += count;
                int remaining = OUTPUT_LIMIT - bytes.size();
                if (remaining > 0) bytes.write(buffer, 0, Math.min(count, remaining));
            }
        }

        Snapshot snapshot() {
            synchronized (this) {
                long count = total;
                return new Snapshot(new String(bytes.toByteArray(), StandardCharsets.UTF_8), count,
                        count > OUTPUT_LIMIT);
            }
        }

        Snapshot snapshot(File file) {
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            long count = file.length();
            try (InputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while (captured.size() < OUTPUT_LIMIT
                        && (read = input.read(buffer, 0, Math.min(buffer.length, OUTPUT_LIMIT - captured.size()))) != -1) {
                    count = Math.max(count, captured.size() + (long) read);
                    int remaining = OUTPUT_LIMIT - captured.size();
                    if (remaining > 0) captured.write(buffer, 0, Math.min(read, remaining));
                }
            } catch (IOException ignored) {
                // A timeout may snapshot a file while the root process is still writing it.
            }
            return new Snapshot(new String(captured.toByteArray(), StandardCharsets.UTF_8), count,
                    count > OUTPUT_LIMIT);
        }
    }

    private static final class Snapshot {
        final String text;
        final long total;
        final boolean truncated;

        Snapshot(String value, long count, boolean wasTruncated) {
            text = value;
            total = count;
            truncated = wasTruncated;
        }
    }

    private final ThreadPoolExecutor[] executors = new ThreadPoolExecutor[Kind.values().length];
    private final Semaphore[] inFlight = new Semaphore[Kind.values().length];

    RootProcessRunner() {
        for (Kind kind : Kind.values()) {
            executors[kind.ordinal()] = executor(kind);
            inFlight[kind.ordinal()] = new Semaphore(1);
        }
    }

    Result run(Starter starter, long timeoutMillis, Kind kind, Runnable finished) {
        return run(starter, timeoutMillis, kind, finished, null);
    }

    Result run(Starter starter, long timeoutMillis, Kind kind, Runnable finished, File outputFile) {
        final Semaphore lane = inFlight[kind.ordinal()];
        if (!lane.tryAcquire()) return Result.busy();
        final Invocation invocation = new Invocation();
        invocation.outputFile = outputFile;
        final AtomicBoolean callableStarted = new AtomicBoolean();
        final AtomicBoolean slotReleased = new AtomicBoolean();
        final AtomicBoolean completionReleased = new AtomicBoolean();
        final Runnable releaseSlot = () -> {
            if (slotReleased.compareAndSet(false, true)) lane.release();
        };
        final Runnable complete = () -> {
            if (completionReleased.compareAndSet(false, true)) {
                try {
                    if (finished != null) finished.run();
                } finally {
                    releaseSlot.run();
                }
            }
        };
        Callable<Void> task = () -> {
            Process process = null;
            Thread reader = null;
            boolean completed = false;
            callableStarted.set(true);
            try {
                process = starter.start();
                invocation.process = process;
                if (Thread.currentThread().isInterrupted() || invocation.cancelled) {
                    invocation.outcome = new Outcome(-1, true);
                    return null;
                }
                try { process.getOutputStream().close(); } catch (Exception ignored) {}
                if (outputFile == null) {
                    final InputStream input = process.getInputStream();
                    reader = new Thread(() -> readOutput(input, invocation.capture), "root-output");
                    invocation.reader = reader;
                    reader.setDaemon(true);
                    reader.start();
                }
                completed = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
                if (!completed) {
                    invocation.outcome = new Outcome(-1, true);
                } else {
                    invocation.outcome = new Outcome(process.exitValue(), false);
                }
            } catch (InterruptedException interrupted) {
                invocation.outcome = new Outcome(-1, true);
            } catch (Exception failure) {
                invocation.outcome = new Outcome(-1, false);
            } finally {
                try {
                    if (process != null) {
                        if (!completed) {
                            try { process.destroyForcibly(); } catch (Throwable ignored) {}
                        } else {
                            try { process.destroy(); } catch (Throwable ignored) {}
                        }
                        waitForExit(process);
                        if (outputFile == null) {
                            close(process.getInputStream());
                            close(process.getErrorStream());
                        }
                    }
                    if (reader != null) {
                        joinReader(reader);
                    }
                    if (outputFile != null) {
                        synchronized (invocation.outputLock) {
                            if (invocation.fileSnapshot == null && outputFile.isFile()) {
                                invocation.fileSnapshot = invocation.capture.snapshot(outputFile);
                            }
                            try { Files.deleteIfExists(outputFile.toPath()); } catch (Exception ignored) {}
                        }
                    }
                } finally {
                    complete.run();
                }
            }
            return null;
        };

        Future<Void> future;
        FutureTask<Void> submitted = new FutureTask<>(task);
        try {
            executors[kind.ordinal()].execute(() -> {
                submitted.run();
                // A cancelled task can be dequeued without invoking its Callable.
                if (!callableStarted.get()) {
                    if (outputFile != null) {
                        try { Files.deleteIfExists(outputFile.toPath()); } catch (Exception ignored) {}
                    }
                    complete.run();
                }
            });
            future = submitted;
        } catch (RejectedExecutionException rejected) {
            releaseSlot.run();
            return Result.busy();
        }
        try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException expected) {
            invocation.cancelled = true;
            future.cancel(false);
            return snapshot(invocation, true, false);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            invocation.cancelled = true;
            future.cancel(false);
            return snapshot(invocation, true, true);
        } catch (ExecutionException failure) {
            return snapshot(invocation, false, false);
        }
        return snapshot(invocation, false, false);
    }

    private static Result snapshot(Invocation invocation, boolean cleanupMayBePending, boolean interrupted) {
        Outcome outcome = invocation.outcome;
        Snapshot captured;
        synchronized (invocation.outputLock) {
            if (invocation.fileSnapshot != null) {
                captured = invocation.fileSnapshot;
            } else if (invocation.outputFile != null && invocation.outputFile.isFile()) {
                captured = invocation.capture.snapshot(invocation.outputFile);
            } else {
                captured = invocation.capture.snapshot();
            }
        }
        boolean timedOut = outcome == null ? cleanupMayBePending : outcome.timedOut;
        int exitCode = outcome == null ? -1 : outcome.exitCode;
        return new Result(exitCode, captured.text, captured.total, captured.truncated,
                invocation.reader != null && invocation.reader.isAlive(), timedOut,
                cleanupMayBePending, false, interrupted);
    }

    private static void readOutput(InputStream input, Capture capture) {
        byte[] buffer = new byte[2048];
        try {
            int count;
            while ((count = input.read(buffer)) != -1) capture.append(buffer, count);
        } catch (Exception ignored) {
            // Cleanup closes the stream after the bounded caller wait.
        }
    }

    private static void close(InputStream input) {
        try { input.close(); } catch (Exception ignored) {}
    }

    private static void waitForExit(Process process) {
        while (true) {
            try {
                process.waitFor();
                return;
            } catch (InterruptedException error) {
                // Cleanup belongs to the worker; keep waiting until the process is gone.
            }
        }
    }

    private static void joinReader(Thread reader) {
        while (true) {
            try {
                reader.join();
                return;
            } catch (InterruptedException error) {
                // Reader termination is required before the lane can be reused.
            }
        }
    }

    private static ThreadPoolExecutor executor(Kind kind) {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "root-runner-" + kind.name().toLowerCase() + "-" + THREADS.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                factory, new ThreadPoolExecutor.AbortPolicy());
    }
}
