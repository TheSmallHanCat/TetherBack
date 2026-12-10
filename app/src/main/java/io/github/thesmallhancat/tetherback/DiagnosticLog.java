package io.github.thesmallhancat.tetherback;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Best-effort, bounded diagnostic events and per-session evidence. */
public final class DiagnosticLog {
    public static final String CURRENT_FILE = "events.log";
    public static final String ROTATED_FILE = "events.log.1";
    private static final int HISTORY_COUNT = 3;
    private static final int MAX_EVENT_BYTES = 64 * 1024;
    private static final int MAX_EVENT_FILE_BYTES = 1024 * 1024;
    private static final int MAX_RECENT_BYTES = 96 * 1024;
    private static final int MAX_EVIDENCE_BYTES = 64 * 1024;
    private static final int MAX_METADATA_BYTES = 16 * 1024;
    private static final int SESSION_RETENTION = 3;
    private static final int MAX_EXPORT_FILE_BYTES = 1024 * 1024;
    private static final int MAX_EXPORT_BYTES = 6 * 1024 * 1024;
    private static final int MAX_EXPORT_MANIFEST_BYTES = 64 * 1024;
    private static final Object LOCK = new Object();
    private static final Map<String, Session> SESSIONS = new HashMap<>();
    private static final String PROCESS_INSTANCE = UUID.randomUUID().toString().substring(0, 8);

    private DiagnosticLog() {}

    public static String beginSession(File directory, String metadata) {
        synchronized (LOCK) {
            File dir = prepareDirectory(directory);
            String id = sessionId();
            SESSIONS.put(key(directory), new Session(id));
            if (dir != null) {
                writeText(new File(dir, sessionFile(id)), "session=" + id + "\nstarted=" + isoNow()
                        + "\nmetadata=\n" + boundedText(metadata, MAX_METADATA_BYTES));
                retainSessions(dir);
            }
            return id;
        }
    }

    public static void record(File directory, String action, String detail) {
        synchronized (LOCK) {
            try {
                File dir = prepareDirectory(directory);
                if (dir == null) return;
                Session session = currentSession(dir, true);
                publishPendingFirstFailure(dir, session);
                session.sequence++;
                byte[] event = eventBytes(session, action, detail);
                File current = new File(dir, CURRENT_FILE);
                if (current.exists() && current.length() + event.length > MAX_EVENT_FILE_BYTES
                        && !rotateEvents(dir)) return;
                if (current.exists() && current.length() + event.length > MAX_EVENT_FILE_BYTES) return;
                append(current, event);
            } catch (Exception ignored) {
                // Diagnostics must never affect networking or recovery.
            }
        }
    }

    public static void firstFailure(File directory, String reason, String detail) {
        synchronized (LOCK) {
            try {
                File dir = prepareDirectory(directory);
                if (dir == null) return;
                Session session = currentSession(dir, true);
                if (session.firstFailurePublished) return;
                if (session.pendingFirstFailure == null) {
                    session.pendingFirstFailure = "session=" + session.id + "\ntime=" + isoNow()
                            + "\nreason=" + safeLine(reason) + "\ndetail=\n" + boundedText(detail, MAX_EVIDENCE_BYTES);
                }
                publishPendingFirstFailure(dir, session);
            } catch (Exception ignored) {}
        }
    }

    private static void publishPendingFirstFailure(File directory, Session session) {
        if (session.pendingFirstFailure == null) return;
        File target = new File(directory, firstFailureFile(session.id));
        try {
            if (!target.isFile()) writeAtomic(target, session.pendingFirstFailure);
            session.pendingFirstFailure = null;
            session.firstFailurePublished = true;
            retainSessions(directory);
        } catch (IOException ignored) {
            // The next event retries the original failure in this session.
        }
    }

    public static void snapshot(File directory, String phase, String content) {
        synchronized (LOCK) {
            try {
                File dir = prepareDirectory(directory);
                if (dir == null) return;
                Session session = currentSession(dir, true);
                boolean first = "failure".equalsIgnoreCase(phase);
                File target = new File(dir, first ? firstSnapshotFile(session.id) : latestSnapshotFile(session.id));
                if (first && target.exists()) return;
                writeAtomic(target, "session=" + session.id + "\ntime=" + isoNow()
                        + "\nphase=" + safeLine(phase) + "\ncontent=\n" + boundedText(content, MAX_EVIDENCE_BYTES));
                retainSessions(dir);
            } catch (Exception ignored) {}
        }
    }

    public static void manualSnapshot(File directory, String evidence) throws IOException {
        synchronized (LOCK) {
            File dir = prepareDirectory(directory);
            if (dir == null) throw new IOException("Diagnostic directory unavailable");
            String id = currentSession(dir, true).id;
            String header = "session=" + id + "\ntime=" + isoNow() + "\nphase=manual\ncontent=\n";
            int remaining = MAX_EVIDENCE_BYTES - header.getBytes(StandardCharsets.UTF_8).length;
            writeAtomic(new File(dir, manualSnapshotFile(id)), header + boundedText(evidence, remaining));
            retainSessions(dir);
        }
    }

    public static String readRecent(File directory) {
        synchronized (LOCK) {
            try {
                if (directory == null || !directory.isDirectory()) return "";
                Session session = currentSession(directory, false);
                ByteArrayOutputStream output = new ByteArrayOutputStream(MAX_RECENT_BYTES);
                appendText(output, "SESSION=" + (session == null ? "(none)" : session.id) + "\n", MAX_RECENT_BYTES);
                byte[] events = recentEventTail(directory);
                int evidenceLimit = MAX_RECENT_BYTES - Math.min(events.length, MAX_RECENT_BYTES / 2);
                if (session != null) {
                    appendFilePrefix(output, new File(directory, sessionFile(session.id)), evidenceLimit);
                    File snapshot = new File(directory, firstSnapshotFile(session.id));
                    int snapshotReserve = (int) Math.min(snapshot.length(), (evidenceLimit - output.size()) / 2);
                    appendFilePrefix(output, new File(directory, firstFailureFile(session.id)), evidenceLimit - snapshotReserve);
                    appendFilePrefix(output, snapshot, evidenceLimit);
                }
                int count = Math.min(events.length, MAX_RECENT_BYTES - output.size());
                int start = events.length - count;
                while (start < events.length && (events[start] & 0xC0) == 0x80) start++;
                output.write(events, start, events.length - start);
                return boundedUtf8(output.toByteArray(), MAX_RECENT_BYTES);
            } catch (Exception ignored) {
                return "";
            }
        }
    }

    /** Exports only helper-owned, fixed-pattern files and never closes the caller's stream. */
    public static void exportTo(File directory, OutputStream output) throws IOException {
        ExportArchive archive;
        synchronized (LOCK) {
            if (directory == null || output == null || !directory.isDirectory()) {
                throw new IOException("diagnostic directory unavailable");
            }
            archive = buildExportArchive(directory);
        }
        NonClosingOutputStream nonClosing = new NonClosingOutputStream(output);
        ZipOutputStream zip = new ZipOutputStream(nonClosing);
        try {
            for (ExportItem item : archive.items) {
                zip.putNextEntry(new ZipEntry(item.name));
                zip.write(item.bytes);
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("MANIFEST.txt"));
            zip.write(archive.manifest);
            zip.closeEntry();
            zip.finish();
        } finally {
            zip.close();
        }
        output.flush();
    }

    private static ExportArchive buildExportArchive(File directory) throws IOException {
            File[] files = directory.listFiles((dir, name) -> isOwnedName(name));
            if (files == null) throw new IOException("cannot list diagnostic directory");
            Session exportSession = currentSession(directory, false);
            String manualName = exportSession == null ? null : manualSnapshotFile(exportSession.id);
            Arrays.sort(files, Comparator
                    .comparingInt((File file) -> file.getName().equals(manualName) ? 0 : 1)
                    .thenComparing(File::getName));
            int budget = MAX_EXPORT_BYTES;
            StringBuilder manifest = new StringBuilder("TetherBack diagnostics\nlimit=" + MAX_EXPORT_BYTES + "\n");
            boolean manifestTruncated = false;
            java.util.List<ExportItem> items = new java.util.ArrayList<>();
            for (File file : files) {
                if (!file.isFile() || Files.isSymbolicLink(file.toPath())) continue;
                int limit = Math.min(MAX_EXPORT_FILE_BYTES, budget);
                if (limit <= 0) break;
                long originalLength = file.length();
                byte[] data = readTailBytes(file, limit);
                items.add(new ExportItem(file.getName(), data));
                budget -= data.length;
                String line = file.getName() + " bytes=" + data.length
                        + (originalLength > data.length ? " truncated=true" : "") + "\n";
                if (manifest.length() + line.length() <= MAX_EXPORT_MANIFEST_BYTES) manifest.append(line);
                else manifestTruncated = true;
            }
            if (manifestTruncated) manifest.append("[TRUNCATED manifest]\n");
            manifest.append("remaining_budget=").append(budget).append('\n');
            byte[] manifestBytes = manifest.toString().getBytes(StandardCharsets.UTF_8);
            return new ExportArchive(items, truncateUtf8(manifestBytes, MAX_EXPORT_MANIFEST_BYTES));
    }

    private static byte[] eventBytes(Session session, String action, String detail) {
        String header = isoNow() + " session=" + session.id
                + " monotonic_ms=" + (System.nanoTime() / 1_000_000L)
                + " process_instance=" + PROCESS_INSTANCE + " seq=" + session.sequence
                + " thread=" + safeLine(Thread.currentThread().getName())
                + " action=" + safeToken(action, "unknown") + "\n";
        byte[] prefix = header.getBytes(StandardCharsets.UTF_8);
        byte[] marker = "[TRUNCATED detail]\n".getBytes(StandardCharsets.UTF_8);
        byte[] suffix = "\n[END EVENT]\n".getBytes(StandardCharsets.UTF_8);
        byte[] value = safeText(detail).getBytes(StandardCharsets.UTF_8);
        int room = Math.max(0, MAX_EVENT_BYTES - prefix.length - suffix.length);
        return value.length <= room ? join(prefix, value, suffix)
                : join(prefix, truncateUtf8(value, Math.max(0, room - marker.length)), marker, suffix);
    }

    private static boolean rotateEvents(File directory) {
        File oldest = new File(directory, "events.log." + HISTORY_COUNT);
        if (oldest.exists() && !oldest.delete()) return false;
        for (int i = HISTORY_COUNT - 1; i >= 1; i--) {
            File source = new File(directory, "events.log." + i);
            if (source.exists()) {
                if (!boundFile(source, MAX_EVENT_FILE_BYTES)) return false;
                File target = new File(directory, "events.log." + (i + 1));
                if (target.exists() && !target.delete()) return false;
                if (!source.renameTo(target)) return false;
            }
        }
        File current = new File(directory, CURRENT_FILE);
        if (current.exists()) {
            if (!boundFile(current, MAX_EVENT_FILE_BYTES)) return false;
            if (!current.renameTo(new File(directory, ROTATED_FILE))) return false;
        }
        return !current.exists();
    }

    private static byte[] recentEventTail(File directory) throws IOException {
        byte[][] parts = new byte[HISTORY_COUNT + 1][];
        int remaining = MAX_RECENT_BYTES;
        for (int i = 0; i < parts.length && remaining > 0; i++) {
            File file = new File(directory, i == 0 ? CURRENT_FILE : CURRENT_FILE + "." + i);
            if (file.isFile()) {
                parts[i] = readTailBytes(file, remaining);
                remaining -= parts[i].length;
            }
        }
        ByteArrayOutputStream tail = new ByteArrayOutputStream(MAX_RECENT_BYTES - remaining);
        for (int i = parts.length - 1; i >= 0; i--) {
            if (parts[i] != null) tail.write(parts[i], 0, parts[i].length);
        }
        return tail.toByteArray();
    }

    private static void appendFilePrefix(ByteArrayOutputStream output, File file, int limit) throws IOException {
        int remaining = limit - output.size();
        if (!file.isFile() || remaining <= 0) return;
        try (FileInputStream input = new FileInputStream(file)) {
            int length = (int) Math.min(input.getChannel().size(), remaining + 1L);
            byte[] prefix = readUpTo(input, length);
            int end = Math.min(prefix.length, remaining);
            while (end > 0 && end < prefix.length && (prefix[end] & 0xC0) == 0x80) end--;
            output.write(prefix, 0, end);
        }
    }

    private static Session currentSession(File directory, boolean create) {
        String key = key(directory);
        Session session = SESSIONS.get(key);
        if (session != null) return session;
        String latest = latestSessionId(directory);
        if (latest != null) {
            session = new Session(latest);
            SESSIONS.put(key, session);
            return session;
        }
        if (!create) return null;
        String id = sessionId();
        session = new Session(id);
        SESSIONS.put(key, session);
        writeText(new File(directory, sessionFile(id)), "session=" + id + "\nstarted=" + isoNow() + "\nmetadata=\nimplicit\n");
        return session;
    }

    private static String latestSessionId(File directory) {
        File[] files = directory.listFiles((dir, name) -> name.startsWith("session-") && name.endsWith(".txt"));
        if (files == null || files.length == 0) return null;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed()
                .thenComparing(File::getName, Comparator.reverseOrder()));
        String name = files[0].getName();
        return name.substring(8, name.length() - 4);
    }

    private static void retainSessions(File directory) {
        File[] files = directory.listFiles((dir, name) -> name.startsWith("session-") && name.endsWith(".txt"));
        if (files == null || files.length <= SESSION_RETENTION) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed()
                .thenComparing(File::getName, Comparator.reverseOrder()));
        for (int i = SESSION_RETENTION; i < files.length; i++) {
            String id = files[i].getName().substring(8, files[i].getName().length() - 4);
            delete(files[i]);
            delete(new File(directory, firstFailureFile(id)));
            delete(new File(directory, firstSnapshotFile(id)));
            delete(new File(directory, latestSnapshotFile(id)));
            delete(new File(directory, manualSnapshotFile(id)));
        }
    }

    private static File prepareDirectory(File directory) {
        try {
            if (directory == null) return null;
            if (!directory.exists() && !directory.mkdirs()) return null;
            return directory.isDirectory() ? directory : null;
        } catch (Exception ignored) { return null; }
    }

    private static boolean boundFile(File file, int limit) {
        if (!file.isFile() || file.length() <= limit) return true;
        File temporary = new File(file.getParentFile(), file.getName() + ".trim");
        try (FileInputStream input = new FileInputStream(file); FileOutputStream output = new FileOutputStream(temporary)) {
            skipFully(input, file.length() - limit);
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
            if (!file.delete() || !temporary.renameTo(file)) {
                delete(temporary);
                return false;
            }
            return file.length() <= limit;
        } catch (Exception ignored) {
            delete(temporary);
            return false;
        }
    }

    private static byte[] readTailBytes(File file, int limit) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            long size = input.getChannel().size();
            int length = (int) Math.min(size, limit);
            input.getChannel().position(size - length);
            return readUpTo(input, length);
        }
    }

    private static byte[] readUpTo(FileInputStream input, int length) throws IOException {
        byte[] bytes = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(bytes, offset, length - offset);
            if (count < 0) return Arrays.copyOf(bytes, offset);
            offset += count;
        }
        return bytes;
    }

    private static boolean isOwnedName(String name) {
        return name.equals(CURRENT_FILE) || name.matches("events\\.log\\.[1-3]")
                || name.matches("session-[A-Za-z0-9T.\\-]+\\.txt")
                || name.matches("first-failure-[A-Za-z0-9T.\\-]+\\.txt")
                || name.matches("snapshot-(first-failure|latest|manual)-[A-Za-z0-9T.\\-]+\\.txt");
    }

    private static void skipFully(FileInputStream input, long bytes) throws IOException {
        while (bytes > 0) {
            long skipped = input.skip(bytes);
            if (skipped > 0) bytes -= skipped;
            else if (input.read() == -1) return;
            else bytes--;
        }
    }

    private static void append(File file, byte[] bytes) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file, true)) {
            output.write(bytes);
            output.flush();
        }
    }

    private static void writeText(File file, String text) {
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
            output.flush();
        } catch (Exception ignored) {}
    }

    private static void writeAtomic(File file, String text) throws IOException {
        Path pending = Files.createTempFile(file.getParentFile().toPath(), ".pending-snapshot-", ".tmp");
        try {
            Files.write(pending, text.getBytes(StandardCharsets.UTF_8));
            Files.move(pending, file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void delete(File file) {
        try { if (file != null) file.delete(); } catch (Exception ignored) {}
    }

    private static String sessionId() {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date()) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String isoNow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    private static String key(File directory) {
        if (directory == null) return "(null)";
        try { return directory.getCanonicalPath(); } catch (Exception ignored) { return directory.getAbsolutePath(); }
    }

    private static String sessionFile(String id) { return "session-" + id + ".txt"; }
    private static String firstFailureFile(String id) { return "first-failure-" + id + ".txt"; }
    private static String firstSnapshotFile(String id) { return "snapshot-first-failure-" + id + ".txt"; }
    private static String manualSnapshotFile(String id) { return "snapshot-manual-" + id + ".txt"; }
    private static String latestSnapshotFile(String id) { return "snapshot-latest-" + id + ".txt"; }

    private static String boundedText(String value, int limit) {
        byte[] bytes = safeText(value).getBytes(StandardCharsets.UTF_8);
        byte[] marker = "\n[TRUNCATED detail]\n".getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= limit) return new String(bytes, StandardCharsets.UTF_8);
        return new String(truncateUtf8(bytes, Math.max(0, limit - marker.length)), StandardCharsets.UTF_8)
                + new String(marker, StandardCharsets.UTF_8);
    }

    private static String boundedUtf8(byte[] bytes, int limit) {
        String value = new String(bytes, 0, Math.min(bytes.length, limit), StandardCharsets.UTF_8);
        while (value.getBytes(StandardCharsets.UTF_8).length > limit && !value.isEmpty()) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static String safeText(String value) { return value == null ? "" : value.replace('\0', ' '); }
    private static String safeLine(String value) { return safeText(value).replace('\r', ' ').replace('\n', ' '); }
    private static String safeToken(String value, String fallback) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,64}") ? value : fallback;
    }

    private static byte[] truncateUtf8(byte[] bytes, int length) {
        int end = Math.min(length, bytes.length);
        if (end < bytes.length) while (end > 0 && (bytes[end] & 0xC0) == 0x80) end--;
        byte[] result = new byte[end];
        System.arraycopy(bytes, 0, result, 0, end);
        return result;
    }

    private static void appendText(ByteArrayOutputStream output, String text, int limit) {
        appendBytes(output, text.getBytes(StandardCharsets.UTF_8), limit - output.size());
    }

    private static void appendBytes(ByteArrayOutputStream output, byte[] bytes, int length) {
        output.write(bytes, 0, Math.min(length, bytes.length));
    }

    private static byte[] join(byte[]... values) {
        int length = 0;
        for (byte[] value : values) length += value.length;
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static final class ExportArchive {
        final java.util.List<ExportItem> items;
        final byte[] manifest;

        ExportArchive(java.util.List<ExportItem> items, byte[] manifest) {
            this.items = items;
            this.manifest = manifest;
        }
    }

    private static final class ExportItem {
        final String name;
        final byte[] bytes;

        ExportItem(String name, byte[] bytes) {
            this.name = name;
            this.bytes = bytes;
        }
    }

    private static final class NonClosingOutputStream extends OutputStream {
        private final OutputStream delegate;

        NonClosingOutputStream(OutputStream delegate) { this.delegate = delegate; }

        @Override public void write(int value) throws IOException { delegate.write(value); }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            delegate.write(bytes, offset, length);
        }
        @Override public void flush() throws IOException { delegate.flush(); }
        @Override public void close() throws IOException { delegate.flush(); }
    }

    private static final class Session {
        final String id;
        long sequence;
        String pendingFirstFailure;
        boolean firstFailurePublished;
        Session(String id) { this.id = id; }
    }
}
