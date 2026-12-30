package io.github.thesmallhancat.tetherback;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ViewFlipper;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Main screen: device probe, session configuration, controls and diagnostics. */
public final class MainActivity extends Activity {
    private static final String STATE_ACTION = "io.github.thesmallhancat.tetherback.STATE";
    private static final String PREFS = "relay";
    private static final String STATE = "state";
    private static final String MESSAGE = "message";
    private static final String DETAIL = "detail";
    private static final String HOTSPOT_REQUIRED = "未检测到已开启的 Wi-Fi 热点。请开启热点后重新点击“检查设备”。";
    private static final int REQUEST_NOTIFICATIONS = 4061;
    private static final int REQUEST_VPN = 4062;
    private static final int REQUEST_EXPORT = 4063;

    private static final int BG = 0xFFF2F6F5;
    private static final int PANEL = Color.WHITE;
    private static final int INK = 0xFF152C2D;
    private static final int MUTED = 0xFF566A6B;
    private static final int TEAL = 0xFF08766A;
    private static final int TEAL_DARK = 0xFF075D53;
    private static final int BORDER = 0xFFDCE6E3;
    private static final int MINT = 0xFFA6F5D5;
    private static final int ALERT = 0xFFA63C2C;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService rootExecutor = Executors.newSingleThreadExecutor();
    private enum UiAction { PROBE, CONFIRM, VPN, START, STOP }

    private static final class UiTicket {
        UiAction action;
        boolean sawStarting;
        boolean serviceChangedDuringProbe;

        UiTicket(UiAction action) {
            this.action = action;
        }
    }

    private UiTicket uiTicket;

    private final AtomicBoolean healthCheckRunning = new AtomicBoolean(false);
    private boolean destroyed;
    private boolean activityVisible;
    private boolean receiverRegistered;
    private String draftUsbInterface;
    private boolean uiBusy;
    private long stateGeneration;

    private SharedPreferences prefs;
    private static final String STATE_PAGE = "ui_page";
    private static final String[] PAGE_NAMES = {"供网", "配置", "诊断"};
    private static final int[] PAGE_ICONS = {R.drawable.ic_share, R.drawable.ic_settings, R.drawable.ic_diagnostics};
    private final Button[] pageButtons = new Button[PAGE_NAMES.length];
    private ViewFlipper pageHost;
    private int selectedPage;
    private TextView statusValue;
    private TextView statusMessage;
    private TextView statusDetail;
    private View statusDot;
    private TextView summaryTitle;
    private TextView gatewaySummary;
    private TextView runtimeSummary;
    private TextView rootInfo;
    private TextView usbInfo;
    private TextView hotspotInfo;
    private TextView phoneInfo;
    private TextView probeTime;
    private TextView diagnostics;
    private View emptyDiagnostics;
    private EditText phoneAddress;
    private EditText gatewayAddress;
    private EditText dnsAddress;
    private CheckBox phoneVpnCheck;
    private CheckBox compatUpstreamCheck;
    private Spinner runtimeSpinner;
    private Spinner usbSpinner;
    private Spinner hotspotSpinner;
    private Button checkButton;
    private Button mainAction;
    private Button stopButton;

    private final List<String> detectedUsbIfaces = new ArrayList<>();
    private String detectedHotspotIface;
    private String detectedHotspotIp;
    private String detectedHotspotSubnet;
    private String lastProbeRaw = "";
    private String lastProbeError = "";
    private String serviceState = "IDLE";
    private StartRequest pendingStart;
    private boolean pendingStartLost;

    private final Runnable healthPoll = () -> {
        if (!activityVisible || destroyed || !isLiveState(serviceState)) {
            return;
        }
        refreshRunningStateIfNeeded();
        scheduleHealthPoll();
    };

    private static final class StartRequest {
        final String usb;
        final String hotspot;
        final String phone;
        final String gateway;
        final String dns;
        final boolean phoneVpn;
        final boolean compatUpstream;
        final int runtimeSeconds;

        StartRequest(String usb, String hotspot, String phone, String gateway, String dns,
                     boolean phoneVpn, boolean compatUpstream, int runtimeSeconds) {
            this.usb = usb;
            this.hotspot = hotspot;
            this.phone = phone;
            this.gateway = gateway;
            this.dns = dns;
            this.phoneVpn = phoneVpn;
            this.compatUpstream = phoneVpn && compatUpstream;
            this.runtimeSeconds = runtimeSeconds;
        }
    }

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (destroyed || intent == null || !STATE_ACTION.equals(intent.getAction())) {
                return;
            }
            stateGeneration++;
            observeServiceCommand(intent.getStringExtra(STATE));
            applyServiceState(intent.getStringExtra(STATE), intent.getStringExtra(MESSAGE),
                    intent.getStringExtra(DETAIL));
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        selectedPage = savedInstanceState == null ? 0 : savedInstanceState.getInt(STATE_PAGE, 0);
        buildUi();
        loadConfiguration(savedInstanceState);
        registerStateReceiver();
        restorePendingStart(savedInstanceState);
        final Context application = getApplicationContext();
        rootExecutor.execute(() -> DiagnosticLog.record(AppDiagnostics.directory(application),
                "app_open", AppDiagnostics.environment(application)));
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (pendingStart != null) {
            outState.putBoolean("pending_start", true);
            outState.putString("pending_usb", pendingStart.usb);
            outState.putString("pending_hotspot", pendingStart.hotspot);
            outState.putString("pending_phone", pendingStart.phone);
            outState.putString("pending_gateway", pendingStart.gateway);
            outState.putString("pending_dns", pendingStart.dns);
            outState.putBoolean("pending_phone_vpn", pendingStart.phoneVpn);
            outState.putBoolean("pending_compat_upstream", pendingStart.compatUpstream);
            outState.putInt("pending_runtime_seconds", pendingStart.runtimeSeconds);
        }
        outState.putString("draft_phone", phoneAddress.getText().toString());
        outState.putString("draft_gateway", gatewayAddress.getText().toString());
        outState.putString("draft_dns", dnsAddress.getText().toString());
        outState.putInt("draft_runtime", selectedRuntimeSeconds());
        outState.putString("draft_usb", detectedUsbIfaces.contains(selected(usbSpinner))
                ? selected(usbSpinner) : draftUsbInterface);
        outState.putInt(STATE_PAGE, selectedPage);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) exportLogsTo(data.getData());
            return;
        }
        if (requestCode != REQUEST_VPN) {
            return;
        }
        final UiTicket ticket = uiTicket;
        if (!ownsUi(ticket, UiAction.VPN)) return;
        StartRequest request = pendingStart;
        pendingStart = null;
        if (request == null || resultCode != RESULT_OK) {
            if (!finishUi(ticket, UiAction.VPN)) return;
            setStatus("已取消", "VPN 授权已取消，未执行 Root 改网。", "如需手机自身经 USB 联网，请重新开始并完成系统授权。", true);
            return;
        }
        dispatchStart(request, ticket);
    }

    private void restorePendingStart(Bundle state) {
        if (state == null || !state.getBoolean("pending_start", false)) {
            return;
        }
        String usb = state.getString("pending_usb");
        String hotspot = state.getString("pending_hotspot");
        String phone = state.getString("pending_phone");
        String gateway = state.getString("pending_gateway");
        String dns = state.getString("pending_dns");
        if (isBlank(usb) || isBlank(hotspot) || isBlank(phone) || isBlank(gateway) || isBlank(dns)) {
            pendingStartLost = true;
            return;
        }
        int runtimeSeconds = state.getInt("pending_runtime_seconds", 7200);
        if (!isRuntimeSeconds(runtimeSeconds)) {
            pendingStartLost = true;
            return;
        }
        if (claimUi(UiAction.VPN) == null) return;
        pendingStart = new StartRequest(usb, hotspot, phone, gateway, dns,
                state.getBoolean("pending_phone_vpn", false),
                state.getBoolean("pending_compat_upstream", true), runtimeSeconds);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityVisible = true;
        if (prefs == null) {
            return;
        }
        if (uiTicket == null) {
            loadSavedState();
        } else {
            renderUiAvailability();
        }
        if (pendingStartLost) {
            pendingStartLost = false;
            setStatus("已取消", "VPN 授权状态丢失，未执行 Root 改网。", "请重新开始并重新确认配置。", true);
        } else if (pendingStart == null) {
            refreshRunningStateIfNeeded();
        }
        scheduleHealthPoll();
    }

    @Override
    protected void onPause() {
        activityVisible = false;
        if (!ownsUi(uiTicket, UiAction.PROBE)) stateGeneration++;
        mainHandler.removeCallbacks(healthPoll);
        super.onPause();
    }

    private void refreshRunningStateIfNeeded() {
        if (uiTicket != null || pendingStart != null) {
            return;
        }
        String savedState = prefs.getString(STATE, "IDLE");
        if ((!isLiveState(savedState) && !needsIdleRecheck(savedState))
                || !healthCheckRunning.compareAndSet(false, true)) {
            return;
        }
        final long checkGeneration = stateGeneration;
        setStatus("核对中", "正在只读核对当前配置…", "不会自动启动、停止或修改网络。", false);
        final Context appContext = getApplicationContext();
        try {
            rootExecutor.execute(() -> {
                RootBridge.Result status = null;
                RootBridge.Result health = null;
                String failure = "";
                try {
                    status = RootBridge.run(appContext, "status");
                    if ((status.success() && "ACTIVE".equals(status.value("STATE")))
                            || isRootBusy(status)) {
                        health = RootBridge.run(appContext, "health");
                    }
                } catch (Throwable error) {
                    failure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
                }
                final RootBridge.Result finalStatus = status;
                final RootBridge.Result finalHealth = health;
                final String finalFailure = failure;
                postIfAlive(() -> {
                    healthCheckRunning.set(false);
                    if (!activityVisible || uiTicket != null || checkGeneration != stateGeneration) {
                        return;
                    }
                    applyLiveCheck(finalStatus, finalHealth, finalFailure);
                });
            });
        } catch (RejectedExecutionException error) {
            healthCheckRunning.set(false);
        }
    }

    private void applyLiveCheck(RootBridge.Result status, RootBridge.Result health, String failure) {
        if (status != null && status.success() && "IDLE".equals(status.value("STATE"))) {
            applyEngineStatus(status);
            return;
        }
        if (!RelayService.isRunningInProcess() && "RECOVERY_REQUIRED".equals(prefs.getString(STATE, "IDLE"))) {
            // A failed stop stays actionable until every component confirms it is idle.
            loadSavedState();
            return;
        }
        if (status == null) {
            applyServiceState("RECONNECTING", "连接待恢复", safe(failure).isEmpty()
                    ? "只读状态核对失败，等待服务恢复。" : safe(failure));
            return;
        }
        boolean statusBusy = isRootBusy(status);
        if (statusBusy && health == null) {
            preserveLiveCheckState(status.raw + "\n状态查询竞争中，请稍后核对。"
                    + (safe(failure).isEmpty() ? "" : "\n健康核对异常：" + safe(failure)),
                    "状态查询竞争中，请稍后核对");
            return;
        }
        if (!statusBusy && !status.success()) {
            applyServiceState("RECOVERY_REQUIRED", "配置已失效", status.raw);
            return;
        }
        if (!statusBusy && !"ACTIVE".equals(status.value("STATE"))) {
            applyServiceState("RECOVERY_REQUIRED", "配置已失效", status.raw);
            return;
        }
        if (health == null) {
            applyServiceState("RECONNECTING", "连接待恢复", "健康核对未返回，等待服务恢复。\n" + status.raw);
            return;
        }
        String statusContention = statusBusy ? "状态查询竞争中，请稍后核对。\n" : "";
        String healthState = value(health, "STATE");
        if (healthState.isEmpty()) {
            healthState = value(health, "HEALTH_STATE");
        }
        String errorCode = value(health, "ERROR_CODE");
        if (!health.success() || "INTEGRITY_LOST".equals(errorCode)
                || "TEMPORARY_UNAVAILABLE".equals(errorCode)
                || "INTEGRITY_LOST".equals(healthState)
                || "TEMPORARY_UNAVAILABLE".equals(healthState)) {
            applyServiceState("RECONNECTING", "连接待恢复", health.raw);
        } else if ("RECOVERING".equals(healthState)) {
            applyServiceState("RECOVERING", "正在恢复连接", health.raw);
        } else if ("ACTIVE".equals(healthState)) {
            String latestServiceState = prefs.getString(STATE, "IDLE");
            if ("RECONNECTING".equals(latestServiceState) || "RECOVERING".equals(latestServiceState)) {
                // Kernel objects can be intact while the service is waiting for
                // an actual USB response. Do not replace that with cached ACTIVE.
                applyServiceState(latestServiceState, prefs.getString(MESSAGE, "连接待恢复"),
                        prefs.getString(DETAIL, "") + "\n" + health.raw);
                return;
            }
            applyServiceState("ACTIVE", "", statusContention
                    + "只读健康状态为 ACTIVE，不代表互联网已验证。\n" + health.raw);
        } else {
            applyServiceState("RECONNECTING", "连接待恢复", health.raw);
        }
    }

    private void preserveLiveCheckState(String detail, String message) {
        String savedState = prefs.getString(STATE, "IDLE");
        applyServiceState(savedState, message, detail);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        activityVisible = false;
        uiTicket = null;
        healthCheckRunning.set(false);
        mainHandler.removeCallbacks(healthPoll);
        if (receiverRegistered) {
            unregisterReceiver(stateReceiver);
            receiverRegistered = false;
        }
        rootExecutor.shutdownNow();
        super.onDestroy();
    }

    private void scheduleHealthPoll() {
        mainHandler.removeCallbacks(healthPoll);
        if (activityVisible && !destroyed && isLiveState(serviceState)) {
            mainHandler.postDelayed(healthPoll, 15000L);
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });

        LinearLayout header = row(18, 5, 12, 5);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_notification);
        logo.setPadding(dp(5), dp(5), dp(5), dp(5));
        logo.setBackground(round(TEAL, TEAL, 10));
        header.addView(logo, new LinearLayout.LayoutParams(dp(32), dp(32)));
        TextView title = text(getString(R.string.app_name), 21, INK, true);
        title.setPadding(dp(10), 0, 0, 0);
        title.setSingleLine();
        title.setAutoSizeTextTypeUniformWithConfiguration(14, 21, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        boolean compact = compactWidth();
        Button help = textButton(compact ? "" : "电脑端帮助");
        help.setContentDescription("电脑端帮助");
        help.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_help, 0, 0, 0);
        help.setCompoundDrawablePadding(compact ? 0 : dp(6));
        if (compact) help.setPadding(dp(14), 0, dp(14), 0);
        help.setOnClickListener(v -> showComputerHelp());
        header.addView(help, new LinearLayout.LayoutParams(compact ? dp(48) : -2, -2));
        root.addView(header);

        pageHost = new ViewFlipper(this);
        root.addView(pageHost, new LinearLayout.LayoutParams(-1, 0, 1));
        pageHost.addView(makePage(statusSection(), detectionSection(), summarySection()));
        pageHost.addView(makePage(configurationSection(), optionsSection(), cautionSection()));
        pageHost.addView(makePage(diagnosticSection(), recoverySection(), logOutput()));

        View divider = new View(this);
        divider.setBackgroundColor(BORDER);
        root.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout tabs = row(8, 2, 8, 2);
        tabs.setBackgroundColor(PANEL);
        for (int i = 0; i < PAGE_NAMES.length; i++) {
            final int index = i;
            Button tab = textButton(PAGE_NAMES[i]);
            tab.setTextSize(12);
            tab.setMinHeight(dp(57));
            tab.setCompoundDrawablePadding(dp(3));
            tab.setPadding(0, dp(6), 0, dp(6));
            tab.setCompoundDrawablesWithIntrinsicBounds(0, PAGE_ICONS[i], 0, 0);
            tab.setOnClickListener(v -> selectPage(index));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            params.setMargins(dp(4), 0, dp(4), 0);
            tabs.addView(tab, params);
            pageButtons[i] = tab;
        }
        root.addView(tabs);
        setContentView(root);
        selectPage(selectedPage);
    }

    private ScrollView makePage(View... sections) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(6), dp(16), dp(20));
        body.setFocusableInTouchMode(true);
        for (int i = 0; i < sections.length; i++) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) params.topMargin = dp(14);
            body.addView(sections[i], params);
        }
        scroll.addView(body);
        return scroll;
    }

    private void selectPage(int requested) {
        int index = requested >= 0 && requested < PAGE_NAMES.length ? requested : 0;
        if (pageHost.getDisplayedChild() != index && getCurrentFocus() instanceof EditText) {
            View field = getCurrentFocus();
            android.view.inputmethod.InputMethodManager keyboard =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(field.getWindowToken(), 0);
            field.clearFocus();
        }
        selectedPage = index;
        pageHost.setDisplayedChild(index);
        if (index == 0) updateSummary();
        for (int i = 0; i < pageButtons.length; i++) {
            Button tab = pageButtons[i];
            boolean active = i == index;
            int color = active ? TEAL : MUTED;
            tab.setSelected(active);
            tab.setTextColor(color);
            tab.setCompoundDrawableTintList(ColorStateList.valueOf(color));
            tab.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private View statusSection() {
        LinearLayout card = panel();
        card.setPadding(dp(18), dp(14), dp(18), dp(18));
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {0xFF093F40, 0xFF086357});
        surface.setCornerRadius(dp(20));
        card.setBackground(surface);
        LinearLayout top = row(0, 0, 0, 0);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout state = column();
        LinearLayout caption = row(0, 0, 0, 0);
        caption.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        caption.addView(statusDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        TextView label = text("共享状态", 13, 0xFFD0EAE1, false);
        label.setPadding(dp(7), 0, 0, 0);
        caption.addView(label);
        state.addView(caption);
        statusValue = text("待命", 30, PANEL, true);
        statusValue.setPadding(0, dp(4), 0, 0);
        state.addView(statusValue);
        top.addView(state, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView path = new ImageView(this);
        path.setImageResource(R.drawable.relay_path);
        path.setAdjustViewBounds(true);
        path.setMaxHeight(dp(96));
        top.addView(path, new LinearLayout.LayoutParams(0, -2, compactWidth() ? 0.55f : 0.85f));
        card.addView(top);
        statusMessage = text("", 14, 0xFFE2F4EE, false);
        statusMessage.setPadding(0, dp(6), 0, 0);
        card.addView(statusMessage);
        statusDetail = text("", 13, 0xFFC4E3DB, false);
        statusDetail.setPadding(0, dp(4), 0, 0);
        card.addView(statusDetail);
        card.addView(space(16));
        mainAction = button("检查设备", MINT, 0xFF063E36);
        mainAction.setTextSize(16);
        mainAction.setMinHeight(dp(52));
        mainAction.setOnClickListener(v -> {
            switch (primaryAction()) {
                case STOP: requestStop(); break;
                case START: beginStart(); break;
                default: probeDevice(); break;
            }
        });
        card.addView(mainAction);
        return card;
    }

    private View summarySection() {
        LinearLayout card = panel();
        summaryTitle = sectionTitle("共享配置");
        Button settings = textButton("修改配置");
        settings.setOnClickListener(v -> selectPage(1));
        card.addView(sectionHeader(summaryTitle, settings));
        gatewaySummary = text("", 16, INK, true);
        runtimeSummary = text("", 16, INK, true);
        card.addView(fieldPair(field("电脑 USB 网关", gatewaySummary), field("运行时长", runtimeSummary), 1.5f));
        return card;
    }

    private void updateSummary() {
        summaryTitle.setText(isLiveState(serviceState) ? "下次共享配置" : "共享配置");
        String gateway = gatewayAddress.getText().toString().trim();
        gatewaySummary.setText(gateway.isEmpty() ? "未填写" : gateway);
        runtimeSummary.setText(runtimeLabel(selectedRuntimeSeconds()));
    }

    private View detectionSection() {
        LinearLayout panel = panel();
        checkButton = textButton("重新检查");
        checkButton.setOnClickListener(v -> probeDevice());
        panel.addView(sectionHeader(sectionTitle("设备检测"), checkButton));
        rootInfo = detectionLine(panel, R.drawable.ic_root, "Root 权限");
        usbInfo = detectionLine(panel, R.drawable.ic_usb, "USB 接口");
        hotspotInfo = detectionLine(panel, R.drawable.ic_share, "热点接口");
        phoneInfo = detectionLine(panel, R.drawable.ic_phone, "手机 VPN");
        probeTime = text("", 13, MUTED, false);
        probeTime.setVisibility(View.GONE);
        probeTime.setPadding(0, dp(8), 0, dp(2));
        panel.addView(probeTime);
        return panel;
    }

    private View configurationSection() {
        LinearLayout panel = panel();
        panel.addView(sectionTitle("网络接口"));
        usbSpinner = spinner();
        updateSpinner(usbSpinner, Collections.emptyList(), "待检测");
        hotspotSpinner = spinner();
        updateSpinner(hotspotSpinner, Collections.emptyList(), "待检测");
        panel.addView(fieldPair(field("USB 接口", usbSpinner), field("热点接口", hotspotSpinner), 1));
        panel.addView(space(16));
        panel.addView(sectionTitle("IPv4 设置"));
        phoneAddress = edit("192.168.137.2", "例如 192.168.137.2");
        gatewayAddress = edit("192.168.137.1", "例如 192.168.137.1");
        panel.addView(field("电脑 USB 网关", gatewayAddress));
        panel.addView(field("手机 USB IPv4 地址", phoneAddress));
        dnsAddress = edit("", "留空使用电脑网关");
        dnsAddress.setImeOptions(EditorInfo.IME_ACTION_DONE);
        panel.addView(field("DNS 服务器", dnsAddress));
        panel.addView(space(10));
        panel.addView(text("两个 USB 地址须在同一 /24 网段内，且不可重复。", 13, MUTED, false));
        return panel;
    }

    private View optionsSection() {
        LinearLayout panel = panel();
        panel.addView(sectionTitle("共享选项"));
        runtimeSpinner = spinner();
        updateSpinner(runtimeSpinner, Arrays.asList("30 分钟", "2 小时", "8 小时"), "2 小时");
        runtimeSpinner.setSelection(1);
        panel.addView(field("运行时长（到期停止共享）", runtimeSpinner));
        panel.addView(space(8));
        phoneVpnCheck = option(panel, "手机自身也使用电脑网络", "使用系统 VPN 通道，无法与其他 VPN 同时使用。");
        phoneVpnCheck.setChecked(prefs.getBoolean("cfg_phone_vpn", false));
        phoneVpnCheck.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("cfg_phone_vpn", checked).apply();
            updateCompatUpstreamEnabled();
        });
        compatUpstreamCheck = option(panel, "兼容应用的网络可用性检测", "开启手机 VPN 后，可将 USB 网络登记为以太网。");
        compatUpstreamCheck.setChecked(prefs.getBoolean("cfg_compat_upstream", true));
        compatUpstreamCheck.setOnCheckedChangeListener((button, checked) ->
                prefs.edit().putBoolean("cfg_compat_upstream", checked).apply());
        updateCompatUpstreamEnabled();
        return panel;
    }

    private CheckBox option(LinearLayout parent, String title, String description) {
        CheckBox box = new CheckBox(this);
        box.setText(title);
        box.setTextColor(INK);
        box.setTextSize(15);
        box.setMinHeight(dp(48));
        box.setPadding(dp(4), 0, 0, 0);
        parent.addView(box);
        TextView note = text(description, 13, MUTED, false);
        note.setPadding(dp(36), 0, 0, dp(4));
        parent.addView(note);
        return box;
    }

    private void updateCompatUpstreamEnabled() {
        if (compatUpstreamCheck != null) {
            boolean enabled = !uiBusy && phoneVpnCheck.isChecked();
            compatUpstreamCheck.setEnabled(enabled);
            compatUpstreamCheck.setTextColor(enabled ? INK : MUTED);
        }
    }

    private View diagnosticSection() {
        LinearLayout panel = panel();
        Button copy = textButton("复制");
        copy.setOnClickListener(v -> copyDiagnostics());
        panel.addView(sectionHeader(sectionTitle("诊断日志"), copy));
        Button mark = secondaryButton("记录故障现场");
        mark.setOnClickListener(v -> captureManualSnapshot());
        Button export = button("导出完整日志", TEAL, PANEL);
        export.setOnClickListener(v -> requestLogExport());
        panel.addView(buttonPair(mark, export));
        LinearLayout empty = column();
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, dp(26), 0, dp(24));
        ImageView log = new ImageView(this);
        log.setImageResource(R.drawable.ic_log_empty);
        empty.addView(log);
        empty.addView(space(10));
        empty.addView(text("暂无检测结果", 16, INK, true), new LinearLayout.LayoutParams(-2, -2));
        TextView hint = text("请在「供网」页检查设备，查看接口与共享状态。", 13, MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, 0);
        empty.addView(hint);
        emptyDiagnostics = empty;
        panel.addView(empty);
        return panel;
    }

    private View logOutput() {
        diagnostics = text("", 13, INK, false);
        diagnostics.setTypeface(Typeface.MONOSPACE);
        diagnostics.setTextIsSelectable(true);
        diagnostics.setPadding(dp(16), dp(14), dp(16), dp(14));
        diagnostics.setBackground(round(PANEL, BORDER, 16));
        diagnostics.setVisibility(View.GONE);
        return diagnostics;
    }

    private View recoverySection() {
        LinearLayout panel = panel();
        panel.addView(sectionTitle("手动恢复"));
        panel.addView(space(6));
        panel.addView(text("共享异常中断时，可停止服务并撤销临时网络配置。", 14, MUTED, false));
        panel.addView(space(14));
        stopButton = secondaryButton("停止并恢复");
        stopButton.setOnClickListener(v -> requestStop());
        panel.addView(stopButton);
        return panel;
    }

    private View cautionSection() {
        TextView note = text("电脑通过 USB 为手机热点供网，仅转发 IPv4。请在电脑上开启网络共享（ICS），并在手机上关闭移动数据。", 13, MUTED, false);
        note.setPadding(dp(4), 0, dp(4), dp(4));
        return note;
    }

    private void registerStateReceiver() {
        IntentFilter filter = new IntentFilter(STATE_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, filter, RelayService.STATE_PERMISSION, null);
        }
        receiverRegistered = true;
    }

    private void loadConfiguration(Bundle draft) {
        String phone = prefs.getString("cfg_phone", "192.168.137.2");
        String gateway = prefs.getString("cfg_gateway", "192.168.137.1");
        String dns = prefs.getString("cfg_dns", "");
        int runtime = prefs.getInt("cfg_runtime_seconds", 7200);
        phoneAddress.setText(draft == null ? phone : draft.getString("draft_phone", phone));
        gatewayAddress.setText(draft == null ? gateway : draft.getString("draft_gateway", gateway));
        dnsAddress.setText(draft == null ? dns : draft.getString("draft_dns", dns));
        selectRuntimeSeconds(draft == null ? runtime : draft.getInt("draft_runtime", runtime));
        draftUsbInterface = draft == null ? null : draft.getString("draft_usb");
        updateSummary();
    }

    private void loadSavedState() {
        applyServiceState(prefs.getString(STATE, "IDLE"), prefs.getString(MESSAGE, ""),
                prefs.getString(DETAIL, ""));
    }

    private void probeDevice() {
        final UiTicket ticket = claimUi(UiAction.PROBE);
        if (ticket == null) {
            return;
        }
        final long probeGeneration = ++stateGeneration;
        setBusy(true);
        setStatus("检查中", "正在读取 Root、USB 和热点状态…", "首次检测需在 Root 管理器中授权本应用。", false);
        final Context appContext = getApplicationContext();
        try {
            rootExecutor.execute(() -> {
                RootBridge.Result result = null;
                RootBridge.Result engineState = null;
                String failure = "";
                try {
                    result = RootBridge.run(appContext, "probe");
                    if (result.success() && "1".equals(result.value("ROOT"))) {
                        engineState = RootBridge.run(appContext, "status");
                    }
                } catch (Throwable error) {
                    failure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
                }
                final RootBridge.Result finalResult = result;
                final RootBridge.Result finalEngineState = engineState;
                final String finalFailure = failure;
                postIfAlive(() -> {
                    try {
                        if (!ownsUi(ticket, UiAction.PROBE)) return;
                        boolean currentState = probeGeneration == stateGeneration;
                        if (currentState) stateGeneration++;
                        if (finalResult == null) {
                            showProbeFailure(finalFailure, currentState);
                        } else {
                            applyProbe(finalResult, currentState, !ticket.serviceChangedDuringProbe);
                            if (currentState && finalEngineState != null) applyEngineStatus(finalEngineState);
                        }
                    } finally {
                        finishUi(ticket, UiAction.PROBE);
                    }
                });
            });
        } catch (RejectedExecutionException error) {
            if (!finishUi(ticket, UiAction.PROBE)) return;
            setStatus("不可用", "Root 执行器已停止。", "请重新打开应用。", true);
        }
    }

    private void applyProbe(RootBridge.Result result, boolean currentState, boolean currentPhoneState) {
        lastProbeRaw = safe(result.raw);
        String root = value(result, "ROOT");
        boolean ok = result.success() && "1".equals(root);
        String usb = value(result, "USB_IFACES");
        String hotspotIface = value(result, "HOTSPOT_IF");
        boolean tethered = ok && "1".equals(value(result, "TETHERED"))
                && !hotspotIface.isEmpty() && !"UNKNOWN".equals(hotspotIface);
        detectedHotspotIface = tethered ? hotspotIface : "";
        detectedHotspotIp = tethered ? value(result, "HOTSPOT_IP") : "";
        detectedHotspotSubnet = tethered ? value(result, "HOTSPOT_SUBNET") : "";
        detectedUsbIfaces.clear();
        Set<String> unique = new LinkedHashSet<>();
        for (String iface : usb.split(",")) {
            if (!iface.trim().isEmpty()) {
                unique.add(iface.trim());
            }
        }
        detectedUsbIfaces.addAll(unique);
        updateSpinner(usbSpinner, detectedUsbIfaces, "未检测到 USB 网卡");
        updateSpinner(hotspotSpinner,
                detectedHotspotIface.isEmpty() ? Collections.emptyList() : Collections.singletonList(detectedHotspotIface),
                "未检测到热点接口");
        selectSpinnerValue(usbSpinner, detectedUsbIfaces.contains(draftUsbInterface)
                ? draftUsbInterface : prefs.getString("cfg_usb", ""));
        if (!detectedUsbIfaces.isEmpty()) draftUsbInterface = null;
        selectSpinnerValue(hotspotSpinner, prefs.getString("cfg_hotspot", ""));
        rootInfo.setText(ok ? "可用" : (root.isEmpty() ? "未确认" : "不可用"));
        rootInfo.setTextColor(ok ? TEAL_DARK : ALERT);
        usbInfo.setText(!ok ? "未确认" : usb.isEmpty() ? "未发现" : join(detectedUsbIfaces));
        String hotspot = !ok ? "未确认" : detectedHotspotIface.isEmpty() ? "未发现" : detectedHotspotIface;
        if (!detectedHotspotIp.isEmpty()) {
            hotspot += "  " + detectedHotspotIp;
        }
        hotspotInfo.setText(hotspot);
        lastProbeError = ok ? "" : value(result, "MESSAGE");
        if (!ok && lastProbeError.isEmpty()) lastProbeError = "Root 或设备接口不可用。";
        boolean mobileData = "1".equals(value(result, "MOBILE_DATA"));
        probeTime.setVisibility(mobileData || !ok ? View.VISIBLE : View.GONE);
        probeTime.setText(ok ? "请关闭移动数据后再开始共享。" : "设备检测失败，请在诊断页查看详情。");
        if (currentState) {
            showProbeStatus();
            String keyInfo = "ROOT=" + display(root) + "\nUSB_IFACES=" + display(usb)
                    + "\nHOTSPOT_IF=" + display(detectedHotspotIface)
                    + "\nHOTSPOT_IP=" + display(detectedHotspotIp)
                    + "\nHOTSPOT_SUBNET=" + display(detectedHotspotSubnet)
                    + "\nPHONE_STATE=" + display(value(result, "PHONE_STATE"))
                    + "\nPHONE_TUN_IF=" + display(value(result, "PHONE_TUN_IF"))
                    + "\nVPN_IP=" + display(value(result, "VPN_IP"));
            showDiagnostics(keyInfo + (lastProbeRaw.isEmpty() ? "" : "\n\n" + lastProbeRaw));
        }
        if (currentPhoneState) updatePhoneInfo(result);
    }

    private void showProbeStatus() {
        if (!lastProbeError.isEmpty()) {
            setStatus("检查失败", lastProbeError, "请在诊断页查看错误详情。", true);
        } else if (isBlank(detectedHotspotIface)) {
            setStatus("热点未就绪", HOTSPOT_REQUIRED, "", true);
        } else if (detectedUsbIfaces.isEmpty()) {
            setStatus("USB 未就绪", "请连接电脑并开启 USB 网络共享，然后重新检查。", "", true);
        } else {
            setStatus("已检查", "请确认电脑已开启网络共享（ICS），并核对配置。", "", false);
        }
    }

    private void updatePhoneInfo(RootBridge.Result result) {
        String phoneState = value(result, "PHONE_STATE");
        String phoneTun = value(result, "PHONE_TUN_IF");
        String vpnIp = value(result, "VPN_IP");
        String phoneSummary = phoneState.isEmpty() ? "待核对" : phoneState;
        if ("IDLE".equals(phoneState)) phoneSummary = "未启动";
        else if ("ACTIVE".equals(phoneState)) phoneSummary = "已应用";
        else if ("RECOVERY_REQUIRED".equals(phoneState)) phoneSummary = "需要恢复";
        if (!phoneTun.isEmpty()) phoneSummary += "  " + phoneTun;
        if (!vpnIp.isEmpty()) phoneSummary += "  " + vpnIp;
        phoneInfo.setText(phoneSummary);
    }

    private void showProbeFailure(String failure, boolean currentState) {
        lastProbeError = "无法读取设备状态，请重新检查设备。";
        probeTime.setVisibility(View.VISIBLE);
        probeTime.setText("设备检测失败：" + safe(failure));
        if (!currentState) return;
        setStatus("检查失败", lastProbeError, safe(failure), true);
        showDiagnostics("probe 异常：" + safe(failure));
    }

    private void applyEngineStatus(RootBridge.Result result) {
        if (isRootBusy(result)) {
            preserveLiveCheckState(result.raw + "\n状态查询竞争中，请稍后核对。", "状态查询竞争中，请稍后核对");
            return;
        }
        String state = result.value("STATE");
        if (result.success() && "IDLE".equals(state) && RelayService.isRunningInProcess()) {
            loadSavedState();
            return;
        }
        updatePhoneInfo(result);
        if (!result.success()) {
            String message = result.value("MESSAGE");
            prefs.edit().putString(STATE, "RECOVERY_REQUIRED").putString(MESSAGE, message)
                    .putString(DETAIL, result.raw).apply();
            applyServiceState("RECOVERY_REQUIRED", message, result.raw);
        } else if ("ACTIVE".equals(state)) {
            String pending = prefs.getString(STATE, "IDLE");
            if ("RECONNECTING".equals(pending) || "RECOVERING".equals(pending)) {
                applyServiceState(pending, prefs.getString(MESSAGE, "连接待恢复"),
                        prefs.getString(DETAIL, "") + "\n" + result.raw);
                return;
            }
            boolean phoneActive = "ACTIVE".equals(result.value("PHONE_STATE"));
            boolean compatActive = phoneActive && "ACTIVE".equals(result.value("UPSTREAM_STATE"));
            String message = compatActive
                    ? "手机兼容网络与热点共享已启动，请分别验证联网"
                    : (phoneActive ? "热点转发与手机 VPN 已启动，请分别验证联网" : "转发配置已应用，请在热点设备上验证联网");
            prefs.edit().putBoolean("phone_active", phoneActive)
                    .putBoolean("compat_active", compatActive)
                    .putString(STATE, "ACTIVE").putString(MESSAGE, message)
                    .putString(DETAIL, result.raw).apply();
            applyServiceState("ACTIVE", message, result.raw);
        } else if ("IDLE".equals(state)) {
            String phone = result.value("PHONE_STATE");
            String upstream = result.value("UPSTREAM_STATE");
            if (!"IDLE".equals(phone) || !"IDLE".equals(upstream)) {
                String message = "手机 VPN 或兼容上游尚未确认停止";
                prefs.edit().putString(STATE, "RECOVERY_REQUIRED").putString(MESSAGE, message)
                        .putString(DETAIL, result.raw).apply();
                applyServiceState("RECOVERY_REQUIRED", message, result.raw);
                return;
            }
            prefs.edit().putBoolean("phone_active", false).putBoolean("compat_active", false)
                    .putString(STATE, "IDLE").putString(MESSAGE, "设备检查完成，当前没有应用登记的共享配置")
                    .putString(DETAIL, result.raw).apply();
            applyServiceState("IDLE", "设备检查完成，当前没有应用登记的共享配置", result.raw);
        }
    }

    private void beginStart() {
        if ("ACTIVE".equalsIgnoreCase(serviceState)) return;
        final UiTicket ticket = claimUi(UiAction.CONFIRM);
        if (ticket == null) {
            return;
        }
        stateGeneration++;
        if (!lastProbeError.isEmpty()) {
            releaseOperation(ticket, lastProbeError);
            return;
        }
        final String usb = selected(usbSpinner);
        final String hotspot = selected(hotspotSpinner);
        final String phone = phoneAddress.getText().toString().trim();
        final String gateway = gatewayAddress.getText().toString().trim();
        final String dnsText = dnsAddress.getText().toString().trim();
        final boolean phoneVpn = phoneVpnCheck.isChecked();
        final boolean compatUpstream = compatUpstreamCheck.isChecked();
        final int runtimeSeconds = selectedRuntimeSeconds();
        if ("".equals(detectedHotspotIface)) {
            releaseOperation(ticket, HOTSPOT_REQUIRED);
            return;
        }
        if (!detectedUsbIfaces.contains(usb) || !hotspot.equals(detectedHotspotIface)) {
            releaseOperation(ticket, "请先点击“检查设备”，并确认 USB 与热点接口已检测到。");
            return;
        }
        EditText invalid = !isIpv4(gateway) ? gatewayAddress : !isIpv4(phone) ? phoneAddress
                : !dnsText.isEmpty() && !isIpv4(dnsText) ? dnsAddress : null;
        if (invalid != null) {
            String error = invalid == dnsAddress ? "请留空或填写有效的 IPv4 地址" : "请填写有效的 IPv4 地址";
            releaseOperation(ticket, "请检查配置页中的 IPv4 地址。");
            selectPage(1);
            invalid.requestFocus();
            invalid.setError(error);
            return;
        }
        showStartConfirmation(usb, hotspot, phone, gateway, dnsText, dnsText.isEmpty() ? gateway : dnsText,
                phoneVpn, compatUpstream, runtimeSeconds);
    }

    private void showStartConfirmation(String usb, String hotspot, String phone, String gateway,
                                       String dnsInput, String effectiveDns, boolean phoneVpn,
                                       boolean compatUpstream,
                                       int runtimeSeconds) {
        final UiTicket ticket = uiTicket;
        if (!ownsUi(ticket, UiAction.CONFIRM)) return;
        final boolean[] applied = {false};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("确认应用临时配置")
                .setMessage("本次将应用临时配置：\n"
                        + "USB 接口：" + usb + "\n"
                        + "热点接口：" + hotspot + "\n"
                        + "手机 USB 地址：" + phone + "/24\n"
                        + "电脑 USB 网关：" + gateway + "\n"
                        + "DNS：" + effectiveDns + (dnsInput.isEmpty() ? "（输入为空，使用网关）" : "") + "\n"
                        + (phoneVpn
                        ? "同时创建手机 VPN 并临时配置 TUN 路由/NAT，手机应用和热点设备都使用 USB；占用 VPN 槽位。\n"
                        : "仅配置热点路由/NAT/DNS，手机自身网络不保证经 USB。\n")
                        + (phoneVpn && compatUpstream ? "兼容模式：将真实 USB 上游登记为以太网，改善部分应用的网络检测。\n" : "")
                        + "阻断热点 IPv6；端到端连通性尚未验证。活动时长：" + runtimeLabel(runtimeSeconds)
                        + "，到时自动停止并恢复。\n\n"
                        + "开始前请确认：USB 网络和热点已开启、手机移动数据已关闭、电脑已开启 ICS。")
                .setNegativeButton("取消", null)
                .setPositiveButton("应用临时配置", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!ownsUi(ticket, UiAction.CONFIRM)) return;
            applied[0] = true;
            dialog.dismiss();
            saveConfig(usb, hotspot, phone, gateway, dnsInput, phoneVpn, compatUpstream, runtimeSeconds);
            setStatus("启动中", "正在应用临时配置…", "", false);
            StartRequest request = new StartRequest(usb, hotspot, phone, gateway,
                    effectiveDns, phoneVpn, compatUpstream, runtimeSeconds);
            // Keep the action gate held while the system VPN consent screen is visible.
            if (phoneVpn) {
                requestVpnAuthorization(request, ticket);
            } else {
                dispatchStart(request, ticket);
            }
        }));
        dialog.setOnDismissListener(ignored -> {
            if (!applied[0]) {
                finishUi(ticket, UiAction.CONFIRM);
            }
        });
        dialog.show();
    }

    private void requestVpnAuthorization(StartRequest request, UiTicket ticket) {
        if (!transferUi(ticket, UiAction.CONFIRM, UiAction.VPN)) return;
        pendingStart = request;
        try {
            Intent prepare = VpnService.prepare(this);
            if (prepare == null) {
                pendingStart = null;
                dispatchStart(request, ticket);
                return;
            }
            startActivityForResult(prepare, REQUEST_VPN);
        } catch (Throwable error) {
            pendingStart = null;
            if (!finishUi(ticket, UiAction.VPN)) return;
            setStatus("已取消", "无法取得 VPN 授权，未执行 Root 改网。", safe(error.getMessage()), true);
        }
    }

    private void dispatchStart(StartRequest request, UiTicket ticket) {
        if (!transferUi(ticket, UiAction.CONFIRM, UiAction.START)
                && !transferUi(ticket, UiAction.VPN, UiAction.START)) return;
        sendServiceAction(ticket, RelayService.ACTION_START, "STARTING", "正在启动…", request.phoneVpn,
                request.compatUpstream,
                request.runtimeSeconds, request.usb, request.hotspot, request.phone,
                request.gateway, request.dns);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
        }
    }

    private void requestStop() {
        UiTicket ticket = claimUi(UiAction.STOP);
        if (ticket != null) {
            sendServiceAction(ticket, RelayService.ACTION_STOP, "STOPPING", "正在停止并恢复…",
                    false, false, 7200);
        }
    }

    private void sendServiceAction(UiTicket ticket, String action, String transientState, String transientMessage,
                                   boolean phoneVpn, boolean compatUpstream, int runtimeSeconds,
                                   String... startArgs) {
        UiAction kind = RelayService.ACTION_STOP.equals(action) ? UiAction.STOP : UiAction.START;
        if (!ownsUi(ticket, kind)) return;
        stateGeneration++;
        setBusy(true);
        setStatus(labelForState(transientState), transientMessage, "", false);
        Intent intent = new Intent(this, RelayService.class).setAction(action);
        if (RelayService.ACTION_START.equals(action) && startArgs.length >= 5) {
            intent.putExtra("usb", startArgs[0]);
            intent.putExtra("hotspot", startArgs[1]);
            intent.putExtra("phone", startArgs[2]);
            intent.putExtra("gateway", startArgs[3]);
            intent.putExtra("dns", startArgs[4]);
            intent.putExtra("phone_vpn", phoneVpn);
            intent.putExtra("compat_upstream", phoneVpn && compatUpstream);
            intent.putExtra("runtime_seconds", runtimeSeconds);
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Throwable error) {
            if (!finishUi(ticket, kind)) return;
            setStatus("启动失败", "无法启动转发服务。", error.getClass().getSimpleName() + ": " + safe(error.getMessage()), true);
        }
    }

    private void saveConfig(String usb, String hotspot, String phone, String gateway, String dns,
                            boolean phoneVpn, boolean compatUpstream, int runtimeSeconds) {
        prefs.edit().putString("cfg_usb", usb).putString("cfg_hotspot", hotspot)
                .putString("cfg_phone", phone).putString("cfg_gateway", gateway)
                .putString("cfg_dns", dns).putBoolean("cfg_phone_vpn", phoneVpn)
                .putBoolean("cfg_compat_upstream", compatUpstream)
                .putInt("cfg_runtime_seconds", runtimeSeconds).apply();
    }

    private void applyServiceState(String state, String message, String detail) {
        if (destroyed || statusValue == null) {
            return;
        }
        stateGeneration++;
        String actualState = safe(state);
        String nextState = actualState.isEmpty() ? "IDLE" : actualState;
        if (ownsUi(uiTicket, UiAction.PROBE) && !serviceState.equalsIgnoreCase(nextState)) {
            uiTicket.serviceChangedDuringProbe = true;
        }
        serviceState = nextState;
        String shownMessage = safe(message);
        if ("ACTIVE".equalsIgnoreCase(actualState)) {
            shownMessage = prefs.getBoolean("compat_active", false)
                    ? "手机兼容网络与热点共享已启动，请分别验证联网"
                    : (prefs.getBoolean("phone_active", false)
                    ? "热点转发与手机 VPN 已启动，请分别验证联网"
                    : "转发配置已应用，请在热点设备上验证联网");
        }
        String shownDetail = safe(detail);
        String statusExplanation = "";
        if ("RECOVERY_REQUIRED".equalsIgnoreCase(actualState)) {
            statusExplanation = "临时配置未完全撤销，请点击“停止并恢复”重试。";
        } else if ("ERROR".equalsIgnoreCase(actualState)) {
            statusExplanation = "请在诊断页查看错误详情。";
        } else if ("IDLE".equals(nextState) && shownMessage.isEmpty()) {
            shownMessage = "开启 USB 网络共享和热点，关闭移动数据。";
        } else if ("ACTIVE".equals(nextState)) {
            RootBridge.Result session = new RootBridge.Result(0, shownDetail);
            String remaining = session.value("REMAINING_SECONDS");
            if (remaining.matches("[0-9]{1,5}")) {
                statusExplanation = "剩余约 " + (Integer.parseInt(remaining) + 59) / 60 + " 分钟";
            }
            if (!session.value("PHONE_STATE").isEmpty()) {
                updatePhoneInfo(session);
            } else if (prefs.getBoolean("phone_active", false)) {
                phoneInfo.setText(("已应用  " + session.value("VPN_ADDRESS")).trim());
            } else {
                phoneInfo.setText("未启用");
            }
        }
        boolean errorState = "ERROR".equalsIgnoreCase(actualState)
                || "RECOVERY_REQUIRED".equalsIgnoreCase(actualState);
        if ("IDLE".equals(nextState) && ownsUi(uiTicket, UiAction.PROBE)) {
            showProbeStatus();
        } else {
            if ("IDLE".equals(nextState) && !shownDetail.isEmpty()) phoneInfo.setText("未启动");
            setStatus(labelForState(nextState), shownMessage, statusExplanation, errorState);
        }
        if ("IDLE".equals(nextState) && shownDetail.isEmpty() && lastProbeRaw.isEmpty() && lastProbeError.isEmpty()) {
            showDiagnostics("");
        } else {
            showDiagnostics("STATE=" + display(actualState) + "\nMESSAGE=" + display(shownMessage)
                    + "\nDETAIL=" + display(shownDetail)
                    + (lastProbeRaw.isEmpty() ? "" : "\n\n最近一次 probe：\n" + lastProbeRaw));
        }
        updateSummary();
        renderUiAvailability();
        scheduleHealthPoll();
    }

    private String labelForState(String state) {
        if (state.isEmpty() || "IDLE".equalsIgnoreCase(state)) return "待命";
        if ("ACTIVE".equalsIgnoreCase(state)) return "已应用";
        if ("ERROR".equalsIgnoreCase(state)) return "错误";
        if ("RECOVERY_REQUIRED".equalsIgnoreCase(state)) return "需要恢复";
        if ("RECONNECTING".equalsIgnoreCase(state)) return "连接待恢复";
        if ("RECOVERING".equalsIgnoreCase(state)) return "正在恢复";
        if ("STARTING".equalsIgnoreCase(state)) return "启动中";
        if ("STOPPING".equalsIgnoreCase(state)) return "停止中";
        return state;
    }

    private boolean isTerminalState(String state) {
        return "IDLE".equalsIgnoreCase(state)
                || "ACTIVE".equalsIgnoreCase(state)
                || "ERROR".equalsIgnoreCase(state)
                || "RECOVERY_REQUIRED".equalsIgnoreCase(state);
    }

    private boolean isLiveState(String state) {
        return "ACTIVE".equalsIgnoreCase(state)
                || "RECONNECTING".equalsIgnoreCase(state)
                || "RECOVERING".equalsIgnoreCase(state);
    }

    private boolean needsIdleRecheck(String state) {
        return ("STARTING".equals(state) || "STOPPING".equals(state) || "RECOVERY_REQUIRED".equals(state))
                && !RelayService.isRunningInProcess();
    }

    private void showDiagnostics(String content) {
        emptyDiagnostics.setVisibility(content.isEmpty() ? View.VISIBLE : View.GONE);
        diagnostics.setVisibility(content.isEmpty() ? View.GONE : View.VISIBLE);
        diagnostics.setText(content);
    }

    private void copyDiagnostics() {
        final String screenDetails = diagnostics == null ? "" : diagnostics.getText().toString();
        final File logDirectory = new File(getFilesDir(), "diagnostics");
        try {
            rootExecutor.execute(() -> {
                String events = DiagnosticLog.readRecent(logDirectory);
                String value = screenDetails;
                if (!events.isEmpty()) {
                    value += (value.isEmpty() ? "" : "\n\n") + "事件日志：\n" + events;
                }
                final String clipboardText = value;
                postIfAlive(() -> {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("TetherBack 诊断信息", clipboardText));
                        Toast.makeText(this, "诊断详情已复制", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The Activity is shutting down; there is no UI work left to complete.
        }
    }

    private void captureManualSnapshot() {
        if (uiTicket != null) { Toast.makeText(this, "请等待当前操作完成", Toast.LENGTH_SHORT).show(); return; }
        Context application = getApplicationContext();
        try {
            rootExecutor.execute(() -> {
                File directory = AppDiagnostics.directory(application);
                DiagnosticLog.record(directory, "user_report", "用户标记此刻无法联网\n" + AppDiagnostics.power(application));
                RootBridge.Result result = RootBridge.run(application, "diagnose");
                String content = AppDiagnostics.environment(application) + "\n" + result.raw;
                String message;
                try {
                    DiagnosticLog.manualSnapshot(directory, content);
                    DiagnosticLog.firstFailure(directory, "USER_REPORTED", content);
                    DiagnosticLog.snapshot(directory, "failure", content);
                    message = result.success() ? "故障现场已保存" : "已保存现场，设备诊断未成功";
                } catch (java.io.IOException | SecurityException failure) {
                    DiagnosticLog.record(directory, "manual_snapshot_failure", failure.toString());
                    message = "故障现场保存失败，请检查存储空间后重试";
                }
                final String shown = message;
                postIfAlive(() -> Toast.makeText(this, shown, Toast.LENGTH_LONG).show());
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private void requestLogExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip").putExtra(Intent.EXTRA_TITLE,
                        "tetherback-logs-" + System.currentTimeMillis() + ".zip");
        try { startActivityForResult(intent, REQUEST_EXPORT); }
        catch (android.content.ActivityNotFoundException unavailable) {
            Toast.makeText(this, "系统没有文件保存窗口，请使用复制诊断或连接电脑读取", Toast.LENGTH_LONG).show();
        }
    }

    private void exportLogsTo(android.net.Uri uri) {
        Context application = getApplicationContext();
        try {
            rootExecutor.execute(() -> {
                String message;
                try (java.io.OutputStream output = application.getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new java.io.IOException("无法打开目标文件");
                    DiagnosticLog.exportTo(AppDiagnostics.directory(application), output);
                    message = "完整日志已导出";
                } catch (Exception error) {
                    DiagnosticLog.record(AppDiagnostics.directory(application), "export_failure",
                            android.util.Log.getStackTraceString(error));
                    message = "导出失败：" + error.getClass().getSimpleName();
                }
                final String shown = message;
                postIfAlive(() -> Toast.makeText(this, shown, Toast.LENGTH_LONG).show());
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private void showComputerHelp() {
        new AlertDialog.Builder(this)
                .setTitle("电脑端帮助")
                .setMessage("1. 用数据线连接电脑，开启 USB 网络共享。\n\n"
                        + "2. 在 Windows 按 Win + R，输入 ncpa.cpl。打开有线网卡的“属性 → 共享”，开启 Internet 连接共享（ICS），选择手机的 USB 网卡。\n\n"
                        + "3. 查看 USB 网卡的 IPv4 地址，将它填入配置页的“电脑 USB 网关”。常用地址为 192.168.137.1。\n\n"
                        + "4. 开启手机热点，关闭移动数据，断开其他 Wi-Fi 和 VPN，然后点击“检查设备”。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private UiTicket claimUi(UiAction action) {
        if (uiTicket != null) return null;
        uiTicket = new UiTicket(action);
        renderUiAvailability();
        return uiTicket;
    }

    private boolean ownsUi(UiTicket ticket, UiAction action) {
        return ticket != null && ticket == uiTicket && ticket.action == action;
    }

    private boolean transferUi(UiTicket ticket, UiAction from, UiAction to) {
        if (!ownsUi(ticket, from)) return false;
        ticket.action = to;
        return true;
    }

    private boolean finishUi(UiTicket ticket, UiAction action) {
        if (!ownsUi(ticket, action)) return false;
        uiTicket = null;
        renderUiAvailability();
        scheduleHealthPoll();
        return true;
    }

    private void renderUiAvailability() {
        boolean reconnecting = "RECONNECTING".equalsIgnoreCase(serviceState)
                || "RECOVERING".equalsIgnoreCase(serviceState);
        setBusy(!isTerminalState(serviceState), reconnecting);
    }

    private void observeServiceCommand(String state) {
        UiTicket ticket = uiTicket;
        if (ownsUi(ticket, UiAction.START)) {
            if ("STARTING".equalsIgnoreCase(state)) {
                ticket.sawStarting = true;
            } else if ("ACTIVE".equalsIgnoreCase(state) || "ERROR".equalsIgnoreCase(state)
                    || "RECOVERY_REQUIRED".equalsIgnoreCase(state)
                    || "RECONNECTING".equalsIgnoreCase(state) || "RECOVERING".equalsIgnoreCase(state)
                    || (ticket.sawStarting && "IDLE".equalsIgnoreCase(state))) {
                finishUi(ticket, UiAction.START);
            }
        } else if (ownsUi(ticket, UiAction.STOP)
                && ("IDLE".equalsIgnoreCase(state) || "RECOVERY_REQUIRED".equalsIgnoreCase(state)
                || "ERROR".equalsIgnoreCase(state))) {
            finishUi(ticket, UiAction.STOP);
        }
    }

    private void setBusy(boolean busy) {
        setBusy(busy, false);
    }

    private UiAction primaryAction() {
        if (isLiveState(serviceState) || "STOPPING".equals(serviceState)
                || "RECOVERY_REQUIRED".equals(serviceState)) return UiAction.STOP;
        if ("STARTING".equals(serviceState)) return UiAction.START;
        return lastProbeError.isEmpty() && !detectedUsbIfaces.isEmpty() && !isBlank(detectedHotspotIface)
                ? UiAction.START : UiAction.PROBE;
    }

    private void setBusy(boolean busy, boolean allowStop) {
        if (checkButton == null) return;
        if (uiTicket != null) {
            busy = true;
            allowStop = false;
        }
        uiBusy = busy;
        UiAction action = primaryAction();
        boolean canStop = !busy || allowStop;
        mainAction.setEnabled(action == UiAction.STOP ? canStop : !busy);
        mainAction.setText(action == UiAction.STOP ? "停止并恢复" : action == UiAction.START ? "开始共享" : "检查设备");
        mainAction.setAlpha(mainAction.isEnabled() ? 1f : 0.6f);
        checkButton.setEnabled(!busy);
        checkButton.setAlpha(busy ? 0.55f : 1f);
        checkButton.setVisibility(action == UiAction.PROBE ? View.GONE : View.VISIBLE);
        stopButton.setEnabled(canStop);
        stopButton.setAlpha(canStop ? 1f : 0.55f);
        updateCompatUpstreamEnabled();
    }

    private void releaseOperation(UiTicket ticket, String message) {
        if (!finishUi(ticket, UiAction.CONFIRM)) return;
        setStatus("需要修正", message, "未执行 Root 或服务操作。", true);
    }

    private void setStatus(String state, String message, String detail, boolean error) {
        if (destroyed || statusValue == null) return;
        statusValue.setText(state);
        int indicator = error ? 0xFFFFAE95 : "ACTIVE".equals(serviceState) ? 0xFF6AF4AE : 0xFFB6D0CC;
        statusDot.setBackground(round(indicator, indicator, 4));
        statusValue.setTextColor(error ? 0xFFFFCEBD : PANEL);
        statusMessage.setText(message);
        statusMessage.setVisibility(isBlank(message) ? View.GONE : View.VISIBLE);
        statusDetail.setText(detail);
        statusDetail.setVisibility(isBlank(detail) ? View.GONE : View.VISIBLE);
    }

    private void postIfAlive(Runnable runnable) {
        if (destroyed) return;
        mainHandler.post(() -> {
            if (!destroyed) runnable.run();
        });
    }

    private Spinner spinner() {
        Spinner spinner = new Spinner(this);
        spinner.setMinimumHeight(dp(48));
        spinner.setBackground(fieldBackground());
        spinner.setPadding(dp(12), dp(6), dp(12), dp(6));
        return spinner;
    }

    private Drawable fieldBackground() {
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[] {-android.R.attr.state_enabled}, round(BG, BORDER, 10));
        background.addState(new int[] {android.R.attr.state_focused}, round(PANEL, TEAL, 10));
        background.addState(new int[] {}, round(PANEL, 0xFFB7CAC5, 10));
        return background;
    }

    private EditText edit(String value, String hint) {
        EditText edit = new EditText(this);
        edit.setText(value);
        edit.setHint(hint);
        edit.setTextColor(INK);
        edit.setHintTextColor(MUTED);
        edit.setTextSize(16);
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_PHONE);
        edit.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        edit.setPadding(dp(12), dp(8), dp(12), dp(8));
        edit.setMinHeight(dp(48));
        edit.setBackground(fieldBackground());
        return edit;
    }

    private void updateSpinner(Spinner spinner, List<String> items, String emptyLabel) {
        List<String> values = items.isEmpty() ? Collections.singletonList(emptyLabel) : new ArrayList<>(items);
        spinner.setEnabled(!items.isEmpty());
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, values) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                view.setTextColor(spinner.isEnabled() ? INK : MUTED);
                view.setTextSize(15);
                view.setPadding(0, 0, 0, 0);
                view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                        spinner.isEnabled() ? R.drawable.ic_down : 0, 0);
                view.setGravity(Gravity.CENTER_VERTICAL);
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
    }

    private String selected(Spinner spinner) {
        if (spinner == null || spinner.getSelectedItem() == null) return "";
        return spinner.getSelectedItem().toString().trim();
    }

    private int selectedRuntimeSeconds() {
        String value = selected(runtimeSpinner);
        if ("30 分钟".equals(value)) return 1800;
        if ("8 小时".equals(value)) return 28800;
        return 7200;
    }

    private String runtimeLabel(int seconds) {
        if (seconds == 1800) return "30 分钟";
        if (seconds == 28800) return "8 小时";
        return "2 小时";
    }

    private boolean isRuntimeSeconds(int seconds) {
        return seconds == 1800 || seconds == 7200 || seconds == 28800;
    }

    private void selectRuntimeSeconds(int seconds) {
        if (!isRuntimeSeconds(seconds) || runtimeSpinner == null) seconds = 7200;
        runtimeSpinner.setSelection(seconds == 1800 ? 0 : seconds == 28800 ? 2 : 1);
    }

    private void selectSpinnerValue(Spinner spinner, String value) {
        if (spinner == null || value == null || value.isEmpty() || spinner.getAdapter() == null) return;
        for (int index = 0; index < spinner.getAdapter().getCount(); index++) {
            if (value.equals(spinner.getAdapter().getItem(index).toString())) {
                spinner.setSelection(index);
                return;
            }
        }
    }

    private boolean isIpv4(String value) {
        String[] parts = safe(value).split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            try {
                int number = Integer.parseInt(part);
                if (number < 0 || number > 255) return false;
            } catch (NumberFormatException error) {
                return false;
            }
        }
        return true;
    }

    private String value(RootBridge.Result result, String key) {
        try {
            String value = result.value(key);
            return safe(value).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private boolean isRootBusy(RootBridge.Result result) {
        return result != null && "ROOT_BUSY".equals(value(result, "ERROR_CODE"));
    }

    private String safe(String value) { return value == null ? "" : value; }
    private boolean isBlank(String value) { return safe(value).trim().isEmpty(); }
    private String display(String value) { return safe(value).isEmpty() ? "(缺失)" : safe(value); }
    private String join(List<String> values) { return values.isEmpty() ? "" : android.text.TextUtils.join(", ", values); }

    private TextView detectionLine(LinearLayout parent, int icon, String label) {
        boolean compact = compactWidth();
        LinearLayout line = row(0, 8, 0, 8);
        if (compact) line.setOrientation(LinearLayout.VERTICAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(dp(46));
        TextView name = text(label, 15, INK, false);
        name.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0);
        name.setCompoundDrawablePadding(dp(10));
        line.addView(name, new LinearLayout.LayoutParams(-2, -2));
        TextView value = text("未检测", 14, MUTED, false);
        value.setPadding(dp(compact ? 30 : 10), compact ? dp(3) : 0, 0, 0);
        value.setGravity(compact ? Gravity.START : Gravity.END);
        line.addView(value, compact ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1));
        if (parent.getChildCount() > 1) {
            View divider = new View(this);
            divider.setBackgroundColor(BORDER);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, 1);
            params.leftMargin = dp(30);
            parent.addView(divider, params);
        }
        parent.addView(line);
        return value;
    }

    private LinearLayout field(String title, View control) {
        LinearLayout group = column();
        TextView label = text(title, 13, MUTED, false);
        label.setPadding(0, dp(10), 0, dp(5));
        control.setId(View.generateViewId());
        label.setLabelFor(control.getId());
        group.addView(label);
        group.addView(control, new LinearLayout.LayoutParams(-1, -2));
        return group;
    }

    private boolean compactWidth() {
        android.content.res.Configuration config = getResources().getConfiguration();
        return config.screenWidthDp < 350 * config.fontScale;
    }

    private View fieldPair(View first, View second, float firstWeight) {
        if (compactWidth()) {
            LinearLayout stack = column();
            stack.addView(first);
            stack.addView(second);
            return stack;
        }
        LinearLayout pair = row(0, 0, 0, 0);
        pair.setBaselineAligned(false);
        pair.addView(first, new LinearLayout.LayoutParams(0, -2, firstWeight));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.leftMargin = dp(12);
        pair.addView(second, params);
        return pair;
    }

    private TextView sectionTitle(String value) {
        return text(value, 17, INK, true);
    }

    private View sectionHeader(TextView title, Button action) {
        LinearLayout header = row(0, 0, 0, 0);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(action);
        return header;
    }

    private LinearLayout buttonPair(Button first, Button second) {
        final int gap = dp(12);
        LinearLayout pair = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
                int needed = Math.max(buttonWidth(first), buttonWidth(second)) * 2 + gap;
                boolean stack = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && available < needed;
                setOrientation(stack ? VERTICAL : HORIZONTAL);
                for (int i = 0; i < getChildCount(); i++) {
                    LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) getChildAt(i).getLayoutParams();
                    params.width = stack ? LayoutParams.MATCH_PARENT : 0;
                    params.weight = stack ? 0 : 1;
                    params.leftMargin = i == 1 && !stack ? gap : 0;
                    params.topMargin = i == 1 && stack ? gap : 0;
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        pair.setBaselineAligned(false);
        for (Button button : new Button[]{first, second}) {
            button.setSingleLine(false);
            button.setPadding(dp(10), dp(8), dp(10), dp(8));
            pair.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        }
        return pair;
    }

    private int buttonWidth(Button button) {
        int label = (int) Math.ceil(android.text.Layout.getDesiredWidth(button.getText(), button.getPaint()));
        return Math.max(button.getMinimumWidth(), label + button.getCompoundPaddingLeft()
                + button.getCompoundPaddingRight());
    }

    private Button textButton(String label) {
        Button action = button(label, Color.TRANSPARENT, TEAL_DARK);
        action.setPadding(dp(6), 0, dp(6), 0);
        return action;
    }

    private Button secondaryButton(String label) {
        return button(label, 0xFFE7F4F0, TEAL_DARK);
    }

    private Button button(String label, int background, int foreground) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(foreground);
        button.setAllCaps(false);
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22045B54),
                round(background, background, 12), round(PANEL, PANEL, 12)));
        button.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        button.setMinHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setPadding(dp(10), dp(8), dp(10), dp(8));
        return button;
    }

    private TextView text(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        view.setLetterSpacing(0f);
        return view;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout panel() {
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        panel.setBackground(round(PANEL, BORDER, 16));
        return panel;
    }

    private LinearLayout row(int left, int top, int right, int bottom) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(left), dp(top), dp(right), dp(bottom));
        return row;
    }

    private View space(int height) {
        Space space = new Space(this);
        space.setLayoutParams(new LinearLayout.LayoutParams(1, dp(height)));
        return space;
    }

    private GradientDrawable round(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
