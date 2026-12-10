package io.github.thesmallhancat.tetherback;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/** A single, bounded entry point to the packaged engine. No caller supplies shell code. */
public final class RootBridge {
    private static final Semaphore MUTATION_GATE = new Semaphore(1);
    private static final Object SCRIPT_PREPARE_LOCK = new Object();
    private static final RootProcessRunner PROCESS_RUNNER = new RootProcessRunner();
    private static final AtomicLong CALLS = new AtomicLong();

    private RootBridge() {}

    public static final class Result {
        public final int exitCode;
        public final String raw;
        private final Map<String, String> fields;

        Result(int code, String text) {
            exitCode = code;
            raw = text == null ? "" : text;
            Map<String, String> parsed = new LinkedHashMap<>();
            for (String line : raw.split("\\r?\\n")) {
                int separator = line.indexOf('=');
                if (separator > 0 && line.substring(0, separator).matches("[A-Z][A-Z0-9_]*")) {
                    parsed.put(line.substring(0, separator), line.substring(separator + 1));
                }
            }
            fields = Collections.unmodifiableMap(parsed);
        }

        public String value(String key) { return fields.containsKey(key) ? fields.get(key) : ""; }
        public boolean success() { return exitCode == 0 && value("ERROR_CODE").isEmpty(); }
    }

    public static Result run(Context context, String action, String... arguments) {
        File diagnostics = diagnosticsDirectory(context);
        long call = CALLS.incrementAndGet();
        long began = android.os.SystemClock.elapsedRealtime();
        DiagnosticLog.record(diagnostics, "root_request", "call=" + call + " action=" + action
                + " uptime_ms=" + began + " arguments=" + java.util.Arrays.toString(arguments));
        try {
            Result result = runInternal(context, action, call, began, arguments);
            String detail = "call=" + call + " action=" + action + " success=" + result.success()
                    + " exit=" + result.exitCode + " state=" + resultState(result)
                    + " error=" + (result.success() ? "none" : errorCode(result))
                    + " check=" + (result.value("FAILED_CHECK").isEmpty() ? "none" : diagnosticToken(result.value("FAILED_CHECK")))
                    + " elapsed_ms=" + (android.os.SystemClock.elapsedRealtime() - began)
                    + "\nOUTPUT_BEGIN\n" + result.raw + "\nOUTPUT_END";
            DiagnosticLog.record(diagnostics, "root_result", detail);
            if (!result.success()) DiagnosticLog.firstFailure(diagnostics, "root_" + action, detail);
            return result;
        } catch (Throwable failure) {
            DiagnosticLog.record(diagnostics, action, "failure exception="
                    + failure.getClass().getSimpleName());
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            if (failure instanceof Error) throw (Error) failure;
            throw new IllegalStateException(failure);
        }
    }

    private static Result runInternal(Context context, String action, long call, long began, String... arguments) {
        if (!action.matches("probe|start|status|health|diagnose|heartbeat|stop|phone-start|phone-stop|upstream-start|upstream-stop|upstream-status|upstream-health")) {
            return error("INVALID_ACTION", "不支持的操作");
        }
        final boolean mutation = isMutatingAction(action);
        final boolean upstreamAction = action.startsWith("upstream-");
        if (upstreamAction && arguments.length != 0) return error("INVALID_ARGUMENT", "上游管理不接受外部命令参数");
        if (mutation && !MUTATION_GATE.tryAcquire()) {
            return error("ROOT_BUSY", "已有 Root 修改命令仍在结束，未并发启动新的修改命令。");
        }
        boolean submitted = false;
        try {
                String asset = upstreamAction ? "urt-upstream.sh" : "health".equals(action) ? "urt-health.sh"
                        : "diagnose".equals(action) ? "urt-diagnose.sh" : "urt-engine.sh";
                File script = prepareScript(context.getApplicationContext(), asset);
                File runtime = new File(context.getFilesDir(), "runtime");
                String guard = "";
                if (mutation || action.matches("status|health|diagnose|heartbeat|upstream-status|upstream-health")) {
                    File bootGuard = prepareScript(context.getApplicationContext(), "urt-boot-state.sh");
                    guard = "/system/bin/sh " + quote(bootGuard.getAbsolutePath()) + " "
                            + (mutation ? "reconcile " : "check ") + quote(runtime.getAbsolutePath())
                            + "; urt_boot_exit=$?; if [ \"$urt_boot_exit\" -ne 0 ]; then exit \"$urt_boot_exit\"; fi; ";
                }
                StringBuilder command = new StringBuilder("/system/bin/sh ")
                        .append(quote(script.getAbsolutePath())).append(' ')
                        .append(quote(upstreamAction ? action.substring("upstream-".length()) : action))
                        .append(' ').append(quote(runtime.getAbsolutePath()));
                if ("upstream-start".equals(action)) {
                    File helper = prepareScript(context.getApplicationContext(), "urt-upstream-agent.jar");
                    command.append(' ').append(quote(helper.getAbsolutePath()));
                }
                for (String argument : arguments) {
                    if (argument == null || argument.length() > 128 || argument.indexOf('\0') >= 0
                            || argument.indexOf('\n') >= 0 || argument.indexOf('\r') >= 0) {
                        return error("INVALID_ARGUMENT", "配置包含无效字符");
                    }
                    command.append(' ').append(quote(argument));
                }
                String executable = guard + command;
                if (!upstreamAction && action.matches("stop|health|status|diagnose")) {
                    File upstream = prepareScript(context.getApplicationContext(), "urt-upstream.sh");
                    String prefix = "/system/bin/sh " + quote(upstream.getAbsolutePath()) + " ";
                    String directory = quote(runtime.getAbsolutePath());
                    if ("stop".equals(action)) {
                        executable = guard + prefix + "stop " + directory + "; urt_upstream_exit=$?; "
                                + "if [ \"$urt_upstream_exit\" -ne 0 ]; then exit \"$urt_upstream_exit\"; fi; " + command;
                    } else if ("diagnose".equals(action)) {
                        executable += "; urt_base_exit=$?; " + prefix + "status " + directory
                                + "; exit \"$urt_base_exit\"";
                    } else {
                        executable += "; urt_base_exit=$?; if [ \"$urt_base_exit\" -ne 0 ]; then "
                                + "exit \"$urt_base_exit\"; fi; " + prefix
                                + ("health".equals(action) ? "health " : "status ") + directory;
                    }
                }
                DiagnosticLog.record(diagnosticsDirectory(context), "root_exec", "call=" + call
                        + " queue_ms=" + (android.os.SystemClock.elapsedRealtime() - began)
                        + " engine_sha256=" + fileHash(script) + "\ncommand=su -c " + quote(executable));
                File outputFile = rootOutputFile(context, call);
                final String executableCommand = executable;
                int timeoutSeconds = ("diagnose".equals(action) || action.endsWith("health")) ? 3
                        : ("heartbeat".equals(action) || action.endsWith("status")) ? 5 : 45;
                RootProcessRunner.Kind kind = "diagnose".equals(action)
                        ? RootProcessRunner.Kind.DIAGNOSTIC
                        : action.endsWith("health") ? RootProcessRunner.Kind.HEALTH
                        : "heartbeat".equals(action) ? RootProcessRunner.Kind.HEARTBEAT
                        : action.endsWith("status") ? RootProcessRunner.Kind.STATUS
                        : mutation ? RootProcessRunner.Kind.MUTATION : RootProcessRunner.Kind.READ_ONLY;
                RootProcessRunner.Result execution = PROCESS_RUNNER.run(
                        () -> new ProcessBuilder("su", "-c", executableCommand)
                                .redirectErrorStream(true).redirectOutput(outputFile).start(),
                        timeoutSeconds * 1000L, kind, mutation ? MUTATION_GATE::release : null, outputFile);
                submitted = !execution.busy;
                if (execution.busy) {
                    deleteQuietly(outputFile);
                    return error(action.endsWith("health") ? "HEALTH_QUERY_FAILED" : "ROOT_BUSY",
                            action.endsWith("health") ? "健康检查仍在清理，暂未取得新结果。"
                                    : "同类 Root 操作仍在清理，已拒绝重叠调用。");
                }
                if (execution.interrupted) {
                    return error("INTERRUPTED", "操作已中断；已应用配置的恢复由看护租约接管，请重新检查状态。");
                }
                if (execution.timedOut) {
                    String timeoutCode = "diagnose".equals(action) ? "DIAGNOSTIC_TIMEOUT"
                            : action.endsWith("health") ? "HEALTH_QUERY_FAILED" : "ROOT_TIMEOUT";
                    return new Result(-1, "ERROR_CODE=" + timeoutCode + "\nTIMEOUT_SECONDS=" + timeoutSeconds
                            + "\nMESSAGE=Root command timed out; retained output may be incomplete.\n"
                            + "OUTPUT_INCOMPLETE=1\nOUTPUT_TOTAL_BYTES=" + execution.totalBytes
                            + "\nOUTPUT_TRUNCATED=" + (execution.truncated ? 1 : 0)
                            + "\nOUTPUT_READER_ALIVE=" + (execution.readerAlive ? 1 : 0)
                            + "\nCLEANUP_PENDING=" + (execution.cleanupPending ? 1 : 0)
                            + "\n" + execution.output
                            + "\nERROR_CODE=" + timeoutCode
                            + "\nMESSAGE=Root command timed out; retained output may be incomplete.\n");
                }
                String output = execution.output + "\nOUTPUT_TOTAL_BYTES=" + execution.totalBytes
                        + "\nOUTPUT_TRUNCATED=" + (execution.truncated ? 1 : 0)
                        + "\nOUTPUT_READER_ALIVE=" + (execution.readerAlive ? 1 : 0)
                        + "\nCLEANUP_PENDING=" + (execution.cleanupPending ? 1 : 0) + "\n";
                Result result = new Result(execution.exitCode, output);
                if (result.exitCode != 0 && result.value("ERROR_CODE").isEmpty()) {
                    return new Result(result.exitCode, "ERROR_CODE=ROOT_DENIED\n"
                            + "MESSAGE=Root 未获授权或命令执行失败，请在 Root 管理器中授权 TetherBack。\n" + output);
                }
                if (result.success()) {
                    String state = result.value("STATE");
                    boolean valid;
                    if (upstreamAction) valid = "upstream-stop".equals(action)
                            ? "IDLE".equals(result.value("UPSTREAM_STATE"))
                            : "upstream-start".equals(action) ? "ACTIVE".equals(result.value("UPSTREAM_STATE"))
                            : result.value("UPSTREAM_STATE").matches("IDLE|ACTIVE");
                    else if ("phone-start".equals(action)) valid = "ACTIVE".equals(result.value("PHONE_STATE"));
                    else if ("phone-stop".equals(action)) valid = "IDLE".equals(result.value("PHONE_STATE"));
                    else if ("probe".equals(action)) valid = result.value("ROOT").matches("[01]");
                    else if ("stop".equals(action)) valid = "IDLE".equals(state);
                    else if ("diagnose".equals(action)) valid = "IDLE".equals(state)
                            || "ACTIVE".equals(state) || "RECOVERY_REQUIRED".equals(state);
                    else if ("status".equals(action) || "health".equals(action) || "diagnose".equals(action)) {
                        valid = "IDLE".equals(state) || "ACTIVE".equals(state);
                    } else valid = "ACTIVE".equals(state);
                    if (!valid) {
                        return new Result(-1, "ERROR_CODE=INVALID_RESPONSE\n"
                                + "MESSAGE=引擎未返回预期状态，不能确认操作已完成，请检查并恢复。\n" + output);
                    }
                }
                return result;
        } catch (Exception failure) {
                DiagnosticLog.record(diagnosticsDirectory(context), "root_exception", "call=" + call
                        + " action=" + action + "\n" + android.util.Log.getStackTraceString(failure));
                return error("ROOT_UNAVAILABLE", "无法执行 Root 操作：" + clean(failure.getMessage()));
        } finally {
            if (mutation && !submitted) MUTATION_GATE.release();
        }
    }

    private static boolean isMutatingAction(String action) {
        return "start".equals(action) || "stop".equals(action)
                || "phone-start".equals(action) || "phone-stop".equals(action)
                || "upstream-start".equals(action) || "upstream-stop".equals(action);
    }

    private static File diagnosticsDirectory(Context context) {
        try {
            return context == null ? null : new File(context.getFilesDir(), "diagnostics");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static File rootOutputFile(Context context, long call) throws java.io.IOException {
        File cache = context.getCacheDir();
        return File.createTempFile(".root-output-" + call + "-", ".tmp", cache);
    }

    private static void deleteQuietly(File file) {
        try { Files.deleteIfExists(file.toPath()); } catch (Exception ignored) {}
    }

    private static String errorCode(Result result) {
        return diagnosticToken(result.value("ERROR_CODE"));
    }

    private static String diagnosticToken(String value) {
        return value.matches("[A-Z][A-Z0-9_]{0,63}") ? value : "UNKNOWN";
    }

    private static String resultState(Result result) {
        String state = result.value("STATE");
        if (state.isEmpty()) state = result.value("PHONE_STATE");
        if (state.isEmpty()) state = result.value("UPSTREAM_STATE");
        return state.matches("[A-Z][A-Z0-9_]{0,63}") ? state : "UNKNOWN";
    }

    private static String fileHash(File file) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        StringBuilder value = new StringBuilder();
        for (byte octet : digest) value.append(String.format(java.util.Locale.ROOT, "%02x", octet & 255));
        return value.toString();
    }

    static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }

    private static Result error(String code, String message) {
        return new Result(-1, "ERROR_CODE=" + code + "\nMESSAGE=" + clean(message) + "\n");
    }

    private static String clean(String text) {
        return text == null ? "未知错误" : text.replace('\n', ' ').replace('\r', ' ');
    }

    private static File prepareScript(Context context, String asset) throws Exception {
        synchronized (SCRIPT_PREPARE_LOCK) {
            return prepareScriptLocked(context, asset);
        }
    }

    private static File prepareScriptLocked(Context context, String asset) throws Exception {
        byte[] contents;
        try (InputStream input = context.getAssets().open(asset);
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            contents = output.toByteArray();
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] expectedHash = digest.digest(contents);
        StringBuilder version = new StringBuilder();
        for (byte value : expectedHash) version.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        // Keep immutable scripts across APK updates: an existing watchdog retains its exact executable.
        int suffix = asset.lastIndexOf('.');
        if (suffix < 0) throw new IllegalArgumentException("缺少资源扩展名");
        String basename = asset.substring(0, suffix);
        File script = new File(context.getFilesDir(), basename + "-" + version.substring(0, 16) + asset.substring(suffix));
        if (Files.isSymbolicLink(script.toPath())) throw new IllegalStateException("资源文件不能是符号链接");
        if (script.exists()) {
            if (MessageDigest.isEqual(expectedHash, digest.digest(Files.readAllBytes(script.toPath())))) {
                if (asset.endsWith(".jar") && !script.setWritable(false, false)) {
                    throw new IllegalStateException("无法保护网络辅助程序");
                }
                return script;
            }
            throw new IllegalStateException("应用内脚本完整性检查失败");
        }
        File temporary = new File(context.getFilesDir(), script.getName() + ".new");
        if (Files.isSymbolicLink(temporary.toPath())) throw new IllegalStateException("临时资源不能是符号链接");
        Files.deleteIfExists(temporary.toPath());
        try (FileOutputStream stream = new FileOutputStream(temporary)) {
            stream.write(contents);
            stream.getFD().sync();
        }
        temporary.setReadable(false, false);
        temporary.setWritable(false, false);
        if (!temporary.setReadable(true, true)
                || (!asset.endsWith(".jar") && !temporary.setWritable(true, true))) {
            throw new IllegalStateException("无法限制脚本文件权限");
        }
        if (!temporary.renameTo(script)) throw new IllegalStateException("无法安装应用内脚本");
        return script;
    }
}
