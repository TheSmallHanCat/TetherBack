package io.github.thesmallhancat.tetherback;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Runs only after an explicit foreground user action; never restarts at boot. */
public final class RelayService extends VpnService {
    private static volatile boolean runningInProcess;

    static boolean isRunningInProcess() { return runningInProcess; }

    public static final String ACTION_START = "io.github.thesmallhancat.tetherback.START";
    static final String STATE_PERMISSION = "io.github.thesmallhancat.tetherback.permission.SERVICE_STATE";
    public static final String ACTION_STOP = "io.github.thesmallhancat.tetherback.STOP";
    public static final String ACTION_STATE = "io.github.thesmallhancat.tetherback.STATE";
    private static final String CHANNEL = "usb_relay";
    private static final int NOTIFICATION = 7;
    // Android delivers the old instance's onDestroy before the successor's onStartCommand.
    // One process-wide queue orders its final cleanup before any successor mutation.
    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // Only the serial worker reads and advances the ID of the command it is processing.
    private int workerStartId;
    private boolean rootCleanupPending;
    private ScheduledFuture<?> monitor;
    private volatile boolean active;
    private volatile boolean applying;
    private volatile boolean destroyed;
    private volatile boolean phoneRequested;
    private volatile boolean compatRequested;
    private volatile PhoneTunnelRelay phoneTunnel;
    private final Object lifecycleLock = new Object();
    private PowerManager.WakeLock wakeLock;
    private final RecoveryPolicy recovery = new RecoveryPolicy();
    private String[] activeConfig;
    private int healthQueryFailures;
    private int pathFailures;
    private long nextPathProbe;
    private String lastPathDetail = "";
    private String upstreamDetail = "";
    private String firstFailureDetail = "";
    private String lastLoggedState = "";
    private boolean dnsWarningSnapshotTaken;
    private long lastCheckElapsed;

    @Override public void onCreate() {
        super.onCreate();
        runningInProcess = true;
        DiagnosticLog.record(AppDiagnostics.directory(this), "service_create", AppDiagnostics.environment(this));
        NotificationChannel channel = new NotificationChannel(CHANNEL, "TetherBack 运行状态",
                NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopIfLatest(startId); return START_NOT_STICKY; }
        Notification notification = notification("正在检查临时转发配置");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION, notification);
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            enqueueStartCommand(startId, () -> stopRelay("用户停止"));
        } else if (ACTION_START.equals(action)) {
            final String[] config = {intent.getStringExtra("usb"), intent.getStringExtra("hotspot"),
                    intent.getStringExtra("phone"), intent.getStringExtra("gateway"), intent.getStringExtra("dns")};
            final boolean enablePhone = intent.getBooleanExtra("phone_vpn", false);
            final boolean enableCompat = enablePhone && intent.getBooleanExtra("compat_upstream", true);
            final int requestedRuntime = intent.getIntExtra("runtime_seconds", 7200);
            enqueueStartCommand(startId, () -> {
                if (destroyed || Thread.currentThread().isInterrupted() || active || applying) return;
                int runtime = requestedRuntime == 1800 || requestedRuntime == 28800 ? requestedRuntime : 7200;
                recovery.begin(SystemClock.elapsedRealtime(), runtime);
                firstFailureDetail = "";
                dnsWarningSnapshotTaken = false;
                compatRequested = enableCompat;
                upstreamDetail = "";
                DiagnosticLog.beginSession(AppDiagnostics.directory(this), AppDiagnostics.environment(this)
                        + "\nphone_vpn=" + enablePhone + "\nruntime_seconds=" + runtime
                        + "\ncompat_upstream=" + enableCompat
                        + "\nusb=" + config[0] + "\nhotspot=" + config[1] + "\nphone_usb_ip=" + config[2]
                        + "\npc_gateway=" + config[3] + "\neffective_dns=" + config[4]);
                activeConfig = config.clone();
                if (!acquireCpuLease(runtime)) return;
                startRelay(config, enablePhone);
            });
        } else {
            stopIfLatest(startId);
        }
        return START_NOT_STICKY;
    }

    private void enqueueStartCommand(int startId, Runnable action) {
        worker.execute(() -> {
            workerStartId = startId;
            action.run();
        });
    }

    private void startRelay(String[] config, boolean enablePhone) {
        if (destroyed) return;
        if (active) {
            publish("ACTIVE", activeMessage(), "重复启动未改变现有配置。");
            return;
        }
        if (enablePhone && VpnService.prepare(this) != null) {
            publish("ERROR", "请先在系统窗口确认 VPN 授权，再开始共享", "VPN 未授权，未执行 Root 启动。");
            finishService();
            return;
        }
        synchronized (lifecycleLock) {
            if (destroyed || Thread.currentThread().isInterrupted()) return;
            phoneRequested = enablePhone;
            applying = true;
        }
        publish("STARTING", "正在应用临时配置", "");
        long now = SystemClock.elapsedRealtime();
        if (!recovery.hasRestartTime(now)) { stopRelay("剩余运行时间不足一分钟，已停止重连"); return; }
        String[] rootArguments = Arrays.copyOf(config, 7);
        rootArguments[5] = Integer.toString(recovery.remainingSeconds(now));
        rootArguments[6] = Long.toString(recovery.deadlineUptimeSeconds());
        boolean previouslyPending = rootCleanupPending;
        rootCleanupPending = true;
        RootBridge.Result result = RootBridge.run(this, "start", rootArguments);
        String startError = result.value("ERROR_CODE");
        rootCleanupPending = previouslyPending || (result.success() && "ACTIVE".equals(result.value("STATE")))
                || "ROOT_TIMEOUT".equals(startError) || "INTERRUPTED".equals(startError);
        if (!result.success()) {
            applying = false;
            publish("RECOVERY_REQUIRED".equals(result.value("ERROR_CODE")) ? "RECOVERY_REQUIRED" : "ERROR",
                    fallback(result.value("MESSAGE"), "启动失败，请查看诊断详情"), result.raw);
            finishService();
            return;
        }
        active = "ACTIVE".equals(result.value("STATE"));
        if (!active) {
            applying = false;
            publish("ERROR", "引擎未确认配置生效，请检查并恢复", result.raw);
            finishService();
            return;
        }
        if (destroyed) return;
        if (enablePhone) {
            try {
                if (destroyed || Thread.currentThread().isInterrupted()) throw new IllegalStateException("操作已取消");
                Network preferredUnderlying = null;
                if (compatRequested) {
                    publish("STARTING", "正在准备应用兼容网络", result.raw);
                    RootBridge.Result beat = RootBridge.run(this, "heartbeat");
                    if (!beat.success()) { abortComposite("无法续期启动租约", beat.raw); return; }
                    RootBridge.Result upstream = RootBridge.run(this, "upstream-start");
                    if (!upstream.success()) {
                        abortComposite(fallback(upstream.value("MESSAGE"), "兼容网络启动失败，可关闭兼容选项使用原方式"), upstream.raw);
                        return;
                    }
                    rememberUpstream(upstream);
                    preferredUnderlying = awaitUpstreamNetwork(upstream);
                    beat = RootBridge.run(this, "heartbeat");
                    if (!beat.success()) { abortComposite("无法续期启动租约", beat.raw); return; }
                }
                RootBridge.Result status = RootBridge.run(this, "status");
                for (int retry = 0; retry < 4 && "ROOT_BUSY".equals(status.value("ERROR_CODE")); retry++) {
                    if (destroyed || Thread.currentThread().isInterrupted()) throw new IllegalStateException("操作已取消");
                    Thread.sleep(150L);
                    status = RootBridge.run(this, "status");
                }
                if (!status.success()) {
                    abortComposite("无法读取 USB 转发状态", status.raw);
                    return;
                }
                publish("STARTING", "正在创建手机 VPN 网络", result.raw);
                phoneTunnel = PhoneTunnelRelay.establish(this, config[0], config[2], status.value("HOTSPOT_IP"),
                        config[4], preferredUnderlying, this::onPhoneFailure);
                if (destroyed || Thread.currentThread().isInterrupted()) throw new IllegalStateException("操作已取消");
                RootBridge.Result phone = RootBridge.run(this, "phone-start", phoneTunnel.address);
                if (!phone.success()) {
                    abortComposite(fallback(phone.value("MESSAGE"), "手机自身联网配置失败"), phone.raw);
                    return;
                }
                if (destroyed || Thread.currentThread().isInterrupted()) throw new IllegalStateException("操作已取消");
                phoneTunnel.start();
                if (!phoneTunnel.isRunning()) throw new IllegalStateException("手机 VPN 转发未启动");
                result = phone;
            } catch (Exception failure) {
                abortComposite("手机 VPN 启动失败：" + fallback(failure.getMessage(), failure.getClass().getSimpleName()),
                        result.raw);
                return;
            }
        }
        applying = false;
        healthQueryFailures = 0;
        pathFailures = 0;
        lastPathDetail = "";
        nextPathProbe = SystemClock.elapsedRealtime() + 30_000;
        publish("ACTIVE", activeMessage(), result.raw + phoneStatistics());
        captureNetworkSnapshot("start");
        lastCheckElapsed = SystemClock.elapsedRealtime();
        monitor = worker.scheduleWithFixedDelay(() -> {
            try { checkLease(); }
            catch (RuntimeException failure) {
                String detail = android.util.Log.getStackTraceString(failure);
                rememberFirstFailure("看护检查出现异常", detail);
                DiagnosticLog.record(AppDiagnostics.directory(this), "monitor_exception", detail);
                publish("RECONNECTING", "检查出现异常，已记录现场", detail);
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    private void abortComposite(String message, String detail) {
        rememberFirstFailure(message, detail);
        closePhoneTunnel();
        RootBridge.Result cleanup = stopOwnedRoot();
        active = false;
        applying = false;
        if (cleanup.success()) {
            publish("ERROR", message, detail + "\nCLEANUP=IDLE\n" + cleanup.raw);
        } else {
            publish("RECOVERY_REQUIRED", "手机 VPN 启动失败，临时配置尚未完全恢复",
                    message + "\n" + detail + "\n" + cleanup.raw);
        }
        finishService();
    }

    private void onPhoneFailure(PhoneTunnelRelay source, String message) {
        worker.execute(() -> {
            if (!destroyed && active && phoneTunnel == source) recoverConnection(message, phoneStatistics());
        });
    }

    private String activeMessage() {
        return phoneRequested ? (compatRequested ? "手机兼容网络与热点共享已启动，请分别验证联网"
                : "热点转发与手机 VPN 已启动，请分别验证联网") : "转发配置已应用，请在热点设备上验证联网";
    }

    private String phoneStatistics() {
        PhoneTunnelRelay tunnel = phoneTunnel;
        return tunnel == null ? "" : "\n" + tunnel.statistics()
                + (compatRequested ? "\nCOMPAT_UPSTREAM=ETHERNET\n" + upstreamDetail : "");
    }

    private void rememberUpstream(RootBridge.Result result) {
        StringBuilder metadata = new StringBuilder();
        for (String key : new String[] {"UPSTREAM_NET_ID", "UPSTREAM_HANDLE", "UPSTREAM_IF",
                "UPSTREAM_IP", "UPSTREAM_RETURN_IP", "UPSTREAM_DEADLINE_UPTIME"}) {
            if (!result.value(key).isEmpty()) metadata.append(key).append('=')
                    .append(result.value(key)).append('\n');
        }
        upstreamDetail = metadata.toString();
    }

    private boolean canRepairUpstream(RootBridge.Result result) {
        PhoneTunnelRelay tunnel = phoneTunnel;
        return compatRequested && tunnel != null && tunnel.isRunning()
                && "ACTIVE".equals(result.value("STATE"))
                && !result.value("UPSTREAM_STATE").isEmpty()
                && ("ACTIVE".equals(result.value("PHONE_STATE"))
                    || "CONFIG_INTACT".equals(result.value("HEALTH")));
    }

    private void recoverUpstream(String reason, String detail) {
        if (destroyed || !active) return;
        long now = SystemClock.elapsedRealtime();
        if (!recovery.hasRestartTime(now)) { stopRelay("剩余运行时间不足一分钟，已停止重连"); return; }
        if (recovery.exhausted(now)) { abortComposite("兼容网络恢复次数已达上限", detail); return; }
        if (!recovery.mayAttempt(now)) { publish("RECONNECTING", "等待兼容网络恢复", detail); return; }
        publish("RECOVERING", "正在恢复应用兼容网络", detail);
        try {
            RootBridge.Result stopped = RootBridge.run(this, "upstream-stop");
            if ("ROOT_BUSY".equals(stopped.value("ERROR_CODE"))) {
                publish("RECONNECTING", "兼容网络正在清理，稍后重试", stopped.raw);
                return;
            }
            if (!stopped.success()) { abortComposite("兼容网络未能完全恢复", stopped.raw); return; }
            RootBridge.Result beat = RootBridge.run(this, "heartbeat");
            if (!beat.success()) { abortComposite("兼容网络恢复租约失败", beat.raw); return; }
            long restartAt = SystemClock.elapsedRealtime();
            if (!recovery.hasRestartTime(restartAt)) { stopRelay("剩余运行时间不足一分钟，已停止重连"); return; }
            recovery.recordAttempt(restartAt);
            RootBridge.Result started = RootBridge.run(this, "upstream-start");
            if (!started.success()) { abortComposite("兼容网络重新登记失败", started.raw); return; }
            Network network = awaitUpstreamNetwork(started);
            PhoneTunnelRelay tunnel = phoneTunnel;
            if (destroyed || Thread.currentThread().isInterrupted() || tunnel == null || !tunnel.isRunning()) {
                throw new IllegalStateException("手机 VPN 已停止");
            }
            if (!setUnderlyingNetworks(new Network[] {network})) throw new IllegalStateException("VPN 未接受兼容上游");
            tunnel.updateUnderlying(getSystemService(ConnectivityManager.class), network, started.value("UPSTREAM_IF"));
            rememberUpstream(started);
            beat = RootBridge.run(this, "heartbeat");
            if (!beat.success()) { abortComposite("兼容网络恢复租约失败", beat.raw); return; }
            healthQueryFailures = 0;
            publish("ACTIVE", activeMessage(), started.raw + phoneStatistics());
        } catch (Exception error) {
            abortComposite("兼容网络恢复失败", detail + "\n" + android.util.Log.getStackTraceString(error));
        }
    }

    @SuppressWarnings("deprecation")
    private Network awaitUpstreamNetwork(RootBridge.Result result) throws Exception {
        String rawHandle = result.value("UPSTREAM_HANDLE");
        if (!rawHandle.matches("[0-9]{1,19}")) throw new IllegalStateException("兼容网络未返回有效标识");
        Network network = Network.fromNetworkHandle(Long.parseLong(rawHandle));
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        long until = SystemClock.elapsedRealtime() + 4500L;
        do {
            if (destroyed || Thread.currentThread().isInterrupted()) throw new IllegalStateException("操作已取消");
            NetworkCapabilities caps = manager == null ? null : manager.getNetworkCapabilities(network);
            LinkProperties links = manager == null ? null : manager.getLinkProperties(network);
            android.net.NetworkInfo info = manager == null ? null : manager.getNetworkInfo(network);
            if (caps != null && links != null && info != null && info.isConnected()
                    && info.getType() == ConnectivityManager.TYPE_ETHERNET
                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && result.value("UPSTREAM_IF").equals(links.getInterfaceName())) return network;
            Thread.sleep(100L);
        } while (SystemClock.elapsedRealtime() < until);
        throw new IllegalStateException("系统尚未确认以太网上游就绪");
    }

    private void closePhoneTunnel() {
        PhoneTunnelRelay tunnel = phoneTunnel;
        phoneTunnel = null;
        if (tunnel != null) tunnel.stopAndWait();
    }

    private void checkLease() {
        if (!active || destroyed) return;
        long checkNow = SystemClock.elapsedRealtime();
        DiagnosticLog.record(AppDiagnostics.directory(this), "monitor_tick", "gap_ms=" + (checkNow - lastCheckElapsed)
                + "\nremaining_seconds=" + recovery.remainingSeconds(checkNow) + "\n" + AppDiagnostics.power(this)
                + "\ncpu_lease_held=" + (wakeLock != null && wakeLock.isHeld()) + phoneStatistics());
        lastCheckElapsed = checkNow;
        if (recovery.remainingSeconds(SystemClock.elapsedRealtime()) <= 0) {
            stopRelay("本次运行时长已结束");
            return;
        }
        RootBridge.Result lease = RootBridge.run(this, "heartbeat");
        if (!lease.success()) {
            recoverConnection("看护续期失败", lease.raw);
            return;
        }
        RootBridge.Result status = RootBridge.run(this, "status");
        boolean statusBusy = "ROOT_BUSY".equals(status.value("ERROR_CODE"));
        if (statusBusy) {
            DiagnosticLog.record(AppDiagnostics.directory(this), "status_busy",
                    "status query overlapped another Root operation; continuing independent checks\n"
                            + status.raw + phoneStatistics());
            // A missing STATE/PHONE_STATE in a contention result is not evidence
            // that the applied configuration or the local tunnel disappeared.
            if (phoneRequested && (phoneTunnel == null || !phoneTunnel.isRunning())) {
                recoverConnection("手机 VPN 或 TUN 路由状态已丢失", status.raw + phoneStatistics());
                return;
            }
        } else if (!status.success()) {
            if (canRepairUpstream(status)) recoverUpstream("兼容网络状态异常", status.raw);
            else recoverConnection("配置状态异常", status.raw);
            return;
        } else if (phoneRequested && (phoneTunnel == null || !phoneTunnel.isRunning()
                || !"ACTIVE".equals(status.value("PHONE_STATE")))) {
            recoverConnection("手机 VPN 或 TUN 路由状态已丢失", status.raw + phoneStatistics());
            return;
        } else if (!"ACTIVE".equals(status.value("STATE"))) {
            recoverConnection("原配置已结束", status.raw);
            return;
        } else if (compatRequested && !"ACTIVE".equals(status.value("UPSTREAM_STATE"))) {
            recoverUpstream("应用兼容网络已结束", status.raw);
            return;
        }
        RootBridge.Result health = RootBridge.run(this, "health");
        if (!health.success()) {
            if ("HEALTH_QUERY_FAILED".equals(health.value("ERROR_CODE")) && ++healthQueryFailures < 3) {
                publish("RECONNECTING", "暂时无法核对规则，正在重试", health.raw + phoneStatistics());
                return;
            }
            if (canRepairUpstream(health)) recoverUpstream("兼容网络配置已变化", health.raw);
            else recoverConnection("网络配置已变化，正在检查恢复条件", health.raw);
            return;
        }
        if (!"ACTIVE".equals(health.value("STATE"))) {
            recoverConnection("健康检查发现配置已经结束", health.raw);
            return;
        }
        if (compatRequested && !"ACTIVE".equals(health.value("UPSTREAM_STATE"))) {
            recoverUpstream("应用兼容网络状态已丢失", health.raw);
            return;
        }
        healthQueryFailures = 0;
        recovery.healthy();
        String pathDetail = "";
        long now = SystemClock.elapsedRealtime();
        if (phoneRequested && now >= nextPathProbe) {
            nextPathProbe = now + 30_000;
            DnsPathProbe.Result path = probePhoneDns(activeConfig[4]);
            pathDetail = "\n" + path.detail;
            if (path.reachable) {
                pathFailures = 0;
                lastPathDetail = pathDetail + "\nDNS_PROBE_WARNING=0";
            } else {
                pathFailures++;
                lastPathDetail = pathDetail + "\nDNS_PROBE_WARNING=1\nDNS_PROBE_FAILURES=" + pathFailures
                        + "\nDNS_PROBE_ACTION=DIAGNOSTIC_ONLY";
                DiagnosticLog.record(new java.io.File(getFilesDir(), "diagnostics"), "dns_failure",
                        lastPathDetail + phoneStatistics());
                if (!dnsWarningSnapshotTaken) {
                    dnsWarningSnapshotTaken = true;
                    captureNetworkSnapshot("辅助 DNS 探测无响应");
                }
                // A single resolver or the VPN owner's socket can fail while
                // actual app traffic works. Do not tear down a healthy tunnel
                // based on this auxiliary probe. Integrity and pump failures
                // still use the bounded recovery path above.
            }
        }
        publish("ACTIVE", activeMessage(), health.raw + "\nREMAINING_SECONDS="
                + recovery.remainingSeconds(SystemClock.elapsedRealtime()) + lastPathDetail + phoneStatistics());
    }

    private DnsPathProbe.Result probePhoneDns(String resolver) {
        PhoneTunnelRelay tunnel = phoneTunnel;
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (tunnel == null || manager == null) {
            return new DnsPathProbe.Result(false, "DNS_TRANSPORT=VPN_NETWORK_NOT_READY");
        }
        try {
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                LinkProperties properties = manager.getLinkProperties(network);
                if (properties == null) continue;
                for (LinkAddress address : properties.getLinkAddresses()) {
                    if (tunnel.address.equals(address.getAddress().getHostAddress())) {
                        return DnsPathProbe.probe(resolver, 53, 1200, network::bindSocket);
                    }
                }
            }
            return new DnsPathProbe.Result(false, "DNS_TRANSPORT=VPN_NETWORK_NOT_READY");
        } catch (Exception error) {
            return new DnsPathProbe.Result(false, "DNS_TRANSPORT=VPN_BIND_FAILED\nDNS_TRANSPORT_ERROR="
                    + error.getClass().getSimpleName());
        }
    }

    private void recoverConnection(String reason, String detail) {
        if (destroyed || activeConfig == null) return;
        rememberFirstFailure(reason, detail);
        long now = SystemClock.elapsedRealtime();
        if (!recovery.hasRestartTime(now)) { stopRelay("剩余运行时间不足一分钟，已停止重连"); return; }
        if (recovery.exhausted(now)) {
            abortComposite("十分钟内已恢复三次，停止重试，请检查电脑 ICS 和 USB 连接", detail);
            return;
        }
        if (!recovery.mayAttempt(now)) {
            publish("RECONNECTING", "等待下一次恢复检查", detail);
            return;
        }
        RootBridge.Result probe = RootBridge.run(this, "probe");
        if (!probe.success()) {
            if (!"ROOT_BUSY".equals(probe.value("ERROR_CODE"))) {
                abortComposite("无法读取恢复条件", detail + "\n" + probe.raw);
            } else if (recovery.waitingExpired(SystemClock.elapsedRealtime())) {
                abortComposite("设备检测持续繁忙，恢复等待已超时", probe.raw);
            } else {
                publish("RECONNECTING", "设备检测进行中，稍后重试", probe.raw);
            }
            return;
        }
        String candidates = probe.value("USB_IFACES");
        String usb = null;
        for (String candidate : candidates.split(",")) if (candidate.equals(activeConfig[0])) usb = candidate;
        if (usb == null && !candidates.isEmpty() && !candidates.contains(",")) usb = candidates;
        String hotspot = probe.value("HOTSPOT_IF");
        boolean ready = !hotspot.isEmpty() && !"UNKNOWN".equals(hotspot)
                && RecoveryPolicy.interfacesReady(usb, probe.value("USB_LINK_STATES"),
                        probe.value("HOTSPOT_LINK_STATE"), probe.value("TETHERED"));
        if (!ready) {
            if (recovery.waitingExpired(now)) {
                abortComposite("USB 或热点两分钟内未恢复为 UP，已停止共享", detail + "\n" + probe.raw);
            } else {
                publish("RECONNECTING", "等待电脑 USB 网卡及热点就绪，暂不重建", detail + "\n" + probe.raw);
            }
            return;
        }
        if (!"0".equals(probe.value("MOBILE_DATA")) || !"none".equals(probe.value("CELLULAR_UPSTREAM"))) {
            abortComposite("恢复条件不满足：请关闭手机移动数据并确认 USB 上游", detail + "\n" + probe.raw);
            return;
        }
        if (phoneRequested && VpnService.prepare(this) != null) {
            abortComposite("系统 VPN 授权已变更，请重新确认后开始", detail);
            return;
        }
        recovery.recordAttempt(now);
        publish("RECOVERING", reason, detail);
        if (monitor != null) { monitor.cancel(false); monitor = null; }
        closePhoneTunnel();
        RootBridge.Result cleanup = stopOwnedRoot();
        if (!cleanup.success()) {
            active = false;
            applying = false;
            publish("RECOVERY_REQUIRED", "旧配置未能完全恢复，已停止自动重试", detail + "\n" + cleanup.raw);
            finishService();
            return;
        }
        active = false;
        activeConfig[0] = usb;
        activeConfig[1] = hotspot;
        getSharedPreferences("relay", MODE_PRIVATE).edit().putString("cfg_usb", usb).putString("cfg_hotspot", hotspot).apply();
        // startRelay uses only the remaining monotonic session time; it never calls begin().
        startRelay(activeConfig.clone(), phoneRequested);
    }

    private boolean acquireCpuLease(int seconds) {
        synchronized (lifecycleLock) {
            if (destroyed || Thread.currentThread().isInterrupted()) return false;
            releaseCpuLease();
            PowerManager manager = getSystemService(PowerManager.class);
            wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tetherback:active");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(seconds * 1000L + 120_000L);
            return true;
        }
    }

    private void releaseCpuLease() {
        synchronized (lifecycleLock) {
            PowerManager.WakeLock lock = wakeLock;
            wakeLock = null;
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    private RootBridge.Result stopOwnedRoot() {
        rootCleanupPending = true;
        RootBridge.Result result = RootBridge.run(getApplicationContext(), "stop");
        String code = result.value("ERROR_CODE");
        // A busy or timed-out command may still own the mutation lock after its caller returns.
        rootCleanupPending = "ROOT_BUSY".equals(code) || "ROOT_TIMEOUT".equals(code) || "INTERRUPTED".equals(code);
        return result;
    }

    private void stopRelay(String reason) {
        if (monitor != null) { monitor.cancel(false); monitor = null; }
        publish("STOPPING", "正在停止并恢复", "");
        if (active) captureNetworkSnapshot("before_stop");
        closePhoneTunnel();
        RootBridge.Result result = stopOwnedRoot();
        active = false;
        if (result.success()) {
            publish("IDLE", "已停止并撤销应用创建的配置", reason + "\n" + result.raw);
        } else {
            publish("RECOVERY_REQUIRED", fallback(result.value("MESSAGE"), "恢复未完成，请授权 Root 后重试停止"),
                    reason + "\n" + result.raw);
        }
        finishService();
    }

    private void publish(String state, String message, String detail) {
        boolean terminal = "IDLE".equals(state) || "ERROR".equals(state) || "RECOVERY_REQUIRED".equals(state);
        if (destroyed && !terminal) return;
        if (!state.equals(lastLoggedState)) {
            DiagnosticLog.record(new java.io.File(getFilesDir(), "diagnostics"), "state",
                    state + " " + message + " uptime_ms=" + SystemClock.elapsedRealtime());
            lastLoggedState = state;
        }
        if (("ERROR".equals(state) || "RECOVERY_REQUIRED".equals(state)) && !firstFailureDetail.isEmpty()) {
            detail += "\nFIRST_FAILURE_BEGIN\n" + firstFailureDetail + "\nFIRST_FAILURE_END";
        }
        getSharedPreferences("relay", MODE_PRIVATE).edit().putString("state", state)
                .putString("message", message).putString("detail", detail)
                .putBoolean("phone_active", phoneTunnel != null && phoneTunnel.isRunning())
                .putBoolean("compat_active", "ACTIVE".equals(state) && compatRequested
                        && phoneTunnel != null && phoneTunnel.isRunning()).apply();
        Intent update = new Intent(ACTION_STATE).setPackage(getPackageName());
        update.putExtra("state", state).putExtra("message", message).putExtra("detail", detail);
        sendBroadcast(update, STATE_PERMISSION);
        synchronized (lifecycleLock) {
            if (!destroyed) getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(message));
        }
    }

    private void rememberFirstFailure(String reason, String detail) {
        if (!firstFailureDetail.isEmpty()) return;
        String first = "uptime_ms=" + SystemClock.elapsedRealtime() + "\n" + reason + "\n" + detail;
        firstFailureDetail = first.substring(0, Math.min(first.length(), 8192));
        DiagnosticLog.firstFailure(AppDiagnostics.directory(this), reason, first);
        DiagnosticLog.record(new java.io.File(getFilesDir(), "diagnostics"), "first_failure", firstFailureDetail);
    }

    private void captureNetworkSnapshot(String reason) {
        if (destroyed || Thread.currentThread().isInterrupted()) return;
        RootBridge.Result snapshot = RootBridge.run(this, "diagnose");
        String content = AppDiagnostics.power(this) + phoneStatistics() + "\n" + snapshot.raw;
        DiagnosticLog.snapshot(AppDiagnostics.directory(this), reason, content);
        DiagnosticLog.record(AppDiagnostics.directory(this), "network_snapshot", "phase=" + reason + "\n" + content);
    }

    private Notification notification(String message) {
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), pendingFlags);
        PendingIntent stop = PendingIntent.getForegroundService(this, 1,
                new Intent(this, RelayService.class).setAction(ACTION_STOP), pendingFlags);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("TetherBack").setContentText(message)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "停止并恢复", stop).build()).build();
    }

    private void finishService() {
        int completedStartId = workerStartId;
        releaseCpuLease();
        mainHandler.post(() -> stopIfLatest(completedStartId));
    }

    private void stopIfLatest(int startId) {
        if (!destroyed && stopSelfResult(startId)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    private static String fallback(String value, String other) { return value == null || value.isEmpty() ? other : value; }

    @Override public void onTaskRemoved(Intent rootIntent) {
        DiagnosticLog.record(AppDiagnostics.directory(this), "task_removed", AppDiagnostics.power(this));
        worker.execute(() -> {
            if (!destroyed) stopRelay("应用从最近任务移除");
        });
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        runningInProcess = false;
        DiagnosticLog.record(AppDiagnostics.directory(this), "service_destroy", "active=" + active
                + " applying=" + applying + "\n" + AppDiagnostics.power(this));
        synchronized (lifecycleLock) {
            destroyed = true;
        }
        PhoneTunnelRelay tunnel = phoneTunnel;
        if (tunnel != null) tunnel.requestStop();
        worker.execute(this::finishDestroyedService);
        super.onDestroy();
    }

    private void finishDestroyedService() {
        try {
            if (monitor != null) { monitor.cancel(false); monitor = null; }
            closePhoneTunnel();
            if (!rootCleanupPending) return;
            long deadline = SystemClock.elapsedRealtime() + 45_000L;
            RootBridge.Result result = stopOwnedRoot();
            while ("ROOT_BUSY".equals(result.value("ERROR_CODE")) && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(1000L);
                result = stopOwnedRoot();
            }
            active = false;
            applying = false;
            publish(result.success() ? "IDLE" : "RECOVERY_REQUIRED",
                    result.success() ? "已停止并撤销应用创建的配置" : "恢复未完成，请重试停止", result.raw);
        } finally {
            releaseCpuLease();
        }
    }

    @Override public void onRevoke() {
        PhoneTunnelRelay tunnel = phoneTunnel;
        if (tunnel != null) tunnel.requestStop();
        worker.execute(() -> {
            if (!destroyed) stopRelay("系统 VPN 授权撤销");
        });
    }

    @Override public IBinder onBind(Intent intent) { return super.onBind(intent); }
}
