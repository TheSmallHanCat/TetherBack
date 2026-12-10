package io.github.thesmallhancat.tetherback;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

/** Dependency-free JVM coverage for bounded diagnostic persistence. */
public final class DiagnosticLogTest {
    public static void main(String[] args) throws Exception {
        failedSnapshotPublicationPreservesEvidence();
        failedFirstFailurePublicationRetriesOnRecord();
        manualExportUnderBudgetPressure();
        preservesEvidenceAndRecentEvents();
        Path root = Files.createTempDirectory("tetherback-diagnostics");
        File directory = root.toFile();
        String firstSession = DiagnosticLog.beginSession(directory, "mode=phone-vpn\nprivate=omitted");
        DiagnosticLog.firstFailure(directory, "INTEGRITY_LOST", "FIRST_ERROR");
        DiagnosticLog.firstFailure(directory, "LATER_ERROR", "must not replace first");
        DiagnosticLog.snapshot(directory, "failure", repeat("首", 70000));
        DiagnosticLog.snapshot(directory, "latest", repeat("最", 70000));
        DiagnosticLog.manualSnapshot(directory, "MANUAL_ONE");
        DiagnosticLog.manualSnapshot(directory, "MANUAL_TWO");
        File manual = new File(directory, "snapshot-manual-" + firstSession + ".txt");
        check(read(manual).contains("MANUAL_TWO") && !read(manual).contains("MANUAL_ONE"),
                "manual snapshot did not replace previous capture");
        ByteArrayOutputStream manualExport = new ByteArrayOutputStream();
        DiagnosticLog.exportTo(directory, manualExport);
        check(zipNames(manualExport.toByteArray()).contains(manual.getName()), "manual snapshot missing from export");
        String firstFailure = read(new File(directory, "first-failure-" + firstSession + ".txt"));
        check(firstFailure.contains("FIRST_ERROR") && !firstFailure.contains("LATER_ERROR"), "first failure was overwritten");
        check(read(new File(directory, "snapshot-first-failure-" + firstSession + ".txt")).contains("TRUNCATED"), "UTF-8 snapshot lacked marker");
        check(!read(new File(directory, "snapshot-first-failure-" + firstSession + ".txt")).contains("\ufffd"),
                "snapshot was cut inside a UTF-8 character");
        check(!read(new File(directory, "snapshot-latest-" + firstSession + ".txt")).contains("\ufffd"),
                "latest snapshot was cut inside a UTF-8 character");
        check(DiagnosticLog.readRecent(directory).contains(firstSession), "session metadata was not reported");
        DiagnosticLog.record(directory, "start", repeat("日志", 50000));
        check(read(new File(directory, DiagnosticLog.CURRENT_FILE)).contains("TRUNCATED detail"), "event truncation marker missing");

        String payload = repeat("x", 7000);
        for (int index = 0; index < 180; index++) DiagnosticLog.record(directory, "stop", payload + index);
        check(new File(directory, DiagnosticLog.CURRENT_FILE).length() <= 1024 * 1024, "current log exceeded bound");
        for (int index = 1; index <= 3; index++) {
            File history = new File(directory, "events.log." + index);
            check(!history.exists() || history.length() <= 1024 * 1024, "history exceeded bound");
        }
        check(DiagnosticLog.readRecent(directory).getBytes(StandardCharsets.UTF_8).length <= 96 * 1024, "recent exceeded bound");

        concurrentRecords(directory);
        String sessionTwo = DiagnosticLog.beginSession(directory, "second");
        check(!sessionTwo.equals(firstSession), "session id collided");
        DiagnosticLog.firstFailure(directory, "SECOND", "SECOND_ERROR");
        check(read(new File(directory, "first-failure-" + sessionTwo + ".txt")).contains("SECOND_ERROR"), "new session missing first failure");
        for (int index = 0; index < 4; index++) {
            String retained = DiagnosticLog.beginSession(directory, "retention=" + index);
            DiagnosticLog.firstFailure(directory, "R" + index, "retention-error=" + index);
            check(retained.length() > 10, "session id too short");
        }
        File[] sessions = directory.listFiles((dir, name) -> name.startsWith("session-") && name.endsWith(".txt"));
        check(sessions != null && sessions.length <= 3, "old sessions were not retained within bound");

        check(!manual.exists(), "expired session retained its manual snapshot");

        File oversized = new File(directory, DiagnosticLog.CURRENT_FILE);
        byte[] original = new byte[2 * 1024 * 1024 + 37];
        java.util.Arrays.fill(original, (byte) 'z');
        original[original.length - 1] = '!';
        Files.write(oversized.toPath(), original);
        File sibling = new File(directory, oversized.getName() + ".trim");
        Files.write(sibling.toPath(), new byte[]{42});
        check(DiagnosticLog.readRecent(directory).getBytes(StandardCharsets.UTF_8).length <= 96 * 1024, "oversized read was not bounded");

        File blocked = new File(directory, "blocked-target");
        check(blocked.createNewFile(), "could not create blocked target");
        DiagnosticLog.record(blocked, "start", "must not throw");
        DiagnosticLog.firstFailure(blocked, "ERROR", "must not throw");
        DiagnosticLog.snapshot(blocked, "latest", "must not throw");
        try {
            DiagnosticLog.manualSnapshot(blocked, "must fail");
            throw new AssertionError("manual capture reported success for a non-directory");
        } catch (java.io.IOException expected) {
            check(blocked.isFile(), "failed capture changed destination");
        }
        check(DiagnosticLog.readRecent(blocked).isEmpty(), "blocked target returned data");

        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        DiagnosticLog.exportTo(directory, exported);
        check(exported.size() > 0, "export was empty");
        check(zipNames(exported.toByteArray()).contains("MANIFEST.txt"), "export lacked manifest");
        check(java.util.Arrays.equals(original, Files.readAllBytes(oversized.toPath())), "export changed the source log");
        check(java.util.Arrays.equals(new byte[]{42}, Files.readAllBytes(sibling.toPath())), "export touched the trim file");
        byte[] expected = java.util.Arrays.copyOfRange(original, original.length - 1024 * 1024, original.length);
        boolean found = false;
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(exported.toByteArray()))) {
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (!oversized.getName().equals(entry.getName())) continue;
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = zip.read(buffer)) != -1) data.write(buffer, 0, count);
                check(java.util.Arrays.equals(expected, data.toByteArray()), "export did not contain the exact log tail");
                found = true;
                break;
            }
        }
        check(found, "oversized log missing from export");
        OutputStream caller = new ByteArrayOutputStream();
        DiagnosticLog.exportTo(directory, caller);
        caller.write(1);
        blockingExportDoesNotHoldLock(directory);
    }

    private static void preservesEvidenceAndRecentEvents() throws Exception {
        Path root = Files.createTempDirectory("tetherback-preview");
        File directory = root.toFile();
        try {
            DiagnosticLog.beginSession(directory, "preview");
            String detail = repeat("详细记录", 8192);
            DiagnosticLog.firstFailure(directory, "FIRST_FAILURE", detail);
            DiagnosticLog.snapshot(directory, "failure", "FIRST_SNAPSHOT\n" + detail);
            DiagnosticLog.record(directory, "after_reconnect", "接口已恢复");
            String preview = DiagnosticLog.readRecent(directory);
            check(preview.contains("FIRST_FAILURE") && preview.contains("FIRST_SNAPSHOT"),
                    "large evidence files displaced each other");
            check(preview.contains("接口已恢复"), "large evidence files displaced the newest event");
            check(preview.getBytes(StandardCharsets.UTF_8).length <= 96 * 1024, "preview exceeded byte limit");
            check(!preview.contains("\ufffd"), "preview split a UTF-8 character");

            Files.write(root.resolve(DiagnosticLog.ROTATED_FILE),
                    ("discarded head\n" + detail + "\nprevious tail\n").getBytes(StandardCharsets.UTF_8));
            String rotated = DiagnosticLog.readRecent(directory);
            int previous = rotated.indexOf("previous tail");
            check(previous >= 0 && previous < rotated.indexOf("接口已恢复"), "event order changed across rotation");
            check(!rotated.contains("discarded head") && !rotated.contains("\ufffd"), "incorrect rotated UTF-8 tail");
        } finally {
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(root);
        }
    }

    private static void failedFirstFailurePublicationRetriesOnRecord() throws Exception {
        Path root = Files.createTempDirectory("tetherback-first-failure");
        File directory = root.toFile();
        String id = DiagnosticLog.beginSession(directory, "retry");
        Path target = root.resolve("first-failure-" + id + ".txt");
        Path blocker = target.resolve("block");
        try {
            Files.createDirectory(target);
            Files.createFile(blocker);
            DiagnosticLog.firstFailure(directory, "original", "first detail");
            DiagnosticLog.firstFailure(directory, "later", "different detail");
            DiagnosticLog.record(directory, "while-blocked", "event retained");
            check(Files.isRegularFile(blocker), "failed publication changed the obstructing path");
            check(read(root.resolve(DiagnosticLog.CURRENT_FILE).toFile()).contains("event retained"),
                    "pending first failure blocked event logging");
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root, ".pending-snapshot-*")) {
                check(!files.iterator().hasNext(), "failed publication left a temporary file");
            }
            Files.delete(blocker);
            Files.delete(target);
            DiagnosticLog.record(directory, "after-recovery", "retry");
            String evidence = read(target.toFile());
            check(evidence.contains("reason=original\ndetail=\nfirst detail") && !evidence.contains("different detail"),
                    "retry did not publish the first failure");
            DiagnosticLog.firstFailure(directory, "another", "new detail");
            check(evidence.equals(read(target.toFile())), "completed evidence was overwritten");
        } finally {
            if (Files.isDirectory(target)) Files.deleteIfExists(blocker);
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(root);
        }
    }

    private static void failedSnapshotPublicationPreservesEvidence() throws Exception {
        Path root = Files.createTempDirectory("tetherback-snapshot");
        File directory = root.toFile();
        String session = DiagnosticLog.beginSession(directory, "snapshot");
        Path target = root.resolve("snapshot-latest-" + session + ".txt");
        Path previous = target.resolve("previous.txt");
        try {
            Files.createDirectory(target);
            Files.write(previous, "original".getBytes(StandardCharsets.UTF_8));
            DiagnosticLog.snapshot(directory, "latest", "replacement");
            check("original".equals(read(previous.toFile())), "failed publication discarded existing evidence");
            File[] pending = directory.listFiles((dir, name) ->
                    name.endsWith(".new") || name.startsWith(".pending-snapshot-"));
            check(pending != null && pending.length == 0, "failed publication left a temporary file");
        } finally {
            Files.deleteIfExists(previous);
            Files.deleteIfExists(target);
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(root);
        }
    }

    private static void concurrentRecords(File directory) throws Exception {
        int workers = 4;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            Thread thread = new Thread(() -> {
                ready.countDown();
                try {
                    go.await();
                    for (int j = 0; j < 80; j++) DiagnosticLog.record(directory, "start", "concurrent=" + j);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            });
            threads.add(thread);
            thread.start();
        }
        ready.await();
        go.countDown();
        for (Thread thread : threads) thread.join();
        String events = DiagnosticLog.readRecent(directory);
        check(events.contains("seq="), "concurrent records lacked sequence");
        check(events.contains("thread="), "concurrent records lacked thread");
    }

    private static void blockingExportDoesNotHoldLock(File directory) throws Exception {
        BlockingOutput output = new BlockingOutput();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> export = executor.submit(() -> {
                try { DiagnosticLog.exportTo(directory, output); }
                catch (Exception error) { throw new AssertionError(error); }
            });
            check(output.entered.await(2, TimeUnit.SECONDS), "export did not reach provider");
            Future<?> record = executor.submit(() -> DiagnosticLog.record(directory, "stop", "after-export-snapshot"));
            record.get(2, TimeUnit.SECONDS);
            output.release.countDown();
            export.get(2, TimeUnit.SECONDS);
        } finally {
            output.release.countDown();
            executor.shutdownNow();
        }
    }

    private static final class BlockingOutput extends OutputStream {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();

        @Override public void write(int value) throws java.io.IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            if (entered.getCount() != 0) {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(error);
                }
            }
            delegate.write(bytes, offset, length);
        }
    }

    private static void manualExportUnderBudgetPressure() throws Exception {
        Path root = Files.createTempDirectory("tetherback-manual-export");
        try {
            File directory = root.toFile();
            String sessionId = DiagnosticLog.beginSession(directory, "mode=test");
            DiagnosticLog.manualSnapshot(directory, "MANUAL_UNDER_PRESSURE");
            String manualName = "snapshot-manual-" + sessionId + ".txt";
            byte[] expected = Files.readAllBytes(root.resolve(manualName));
            check(expected.length > 0, "saved manual snapshot is empty");

            byte[] filler = new byte[1024 * 1024];
            for (int i = 0; i < 7; i++) Files.write(root.resolve("first-failure-old" + i + ".txt"), filler);
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            DiagnosticLog.exportTo(directory, archive);
            ByteArrayOutputStream manual = new ByteArrayOutputStream();
            long fillerBytes = 0;
            byte[] buffer = new byte[8192];
            try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(archive.toByteArray()))) {
                for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    int count;
                    while ((count = zip.read(buffer)) != -1) {
                        if (manualName.equals(entry.getName())) manual.write(buffer, 0, count);
                        if (entry.getName().startsWith("first-failure-old")) fillerBytes += count;
                    }
                }
            }
            check(fillerBytes >= 5L * filler.length && fillerBytes < 7L * filler.length,
                    "archive budget was not exercised");
            check(java.util.Arrays.equals(expected, manual.toByteArray()),
                    "current manual snapshot missing or incomplete when archive budget is full");
        } finally {
            try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
                for (Path child : children) Files.deleteIfExists(child);
            }
            Files.deleteIfExists(root);
        }
    }

    private static List<String> zipNames(byte[] bytes) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) names.add(entry.getName());
        }
        return names;
    }

    private static String read(File file) throws Exception {
        return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(count);
        for (int index = 0; index < count; index++) result.append(value);
        return result.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
