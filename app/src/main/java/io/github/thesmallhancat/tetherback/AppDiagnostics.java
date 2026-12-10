package io.github.thesmallhancat.tetherback;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import java.io.File;
import java.util.List;

/** Local environment and process history only; performs no network requests. */
final class AppDiagnostics {
    static File directory(Context context) { return new File(context.getFilesDir(), "diagnostics"); }

    static String environment(Context context) {
        StringBuilder out = new StringBuilder();
        try {
            android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            out.append("app_version=").append(info.versionName)
                    .append("\nversion_code=").append(Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode);
        } catch (Exception error) { out.append("package_query_error=").append(error.getClass().getSimpleName()); }
        out.append("\npid=").append(Process.myPid()).append("\nuid=").append(Process.myUid())
                .append("\nmanufacturer=").append(Build.MANUFACTURER).append("\nmodel=").append(Build.MODEL)
                .append("\nandroid_release=").append(Build.VERSION.RELEASE).append("\nsdk=").append(Build.VERSION.SDK_INT)
                .append("\nnetwork_changes=explicit start/stop, bounded recovery and lease cleanup")
                .append('\n').append(power(context));
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            Network network = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
            out.append("\nactive_network=").append(network == null ? "none" : network.toString());
            if (caps != null) {
                out.append("\ntransport_wifi=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                        .append("\ntransport_cellular=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                        .append("\ntransport_vpn=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                        .append("\ncap_internet=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                        .append("\ncap_validated=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            }
        } catch (Exception error) { out.append("\nnetwork_query_error=").append(error.getClass().getSimpleName()); }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager manager = context.getSystemService(ActivityManager.class);
                List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 5);
                for (int index = 0; index < exits.size(); index++) {
                    ApplicationExitInfo exit = exits.get(index);
                    out.append("\nprevious_exit_").append(index).append(": time_ms=").append(exit.getTimestamp())
                            .append(" reason=").append(exit.getReason()).append(" status=").append(exit.getStatus())
                            .append(" importance=").append(exit.getImportance()).append(" pid=").append(exit.getPid())
                            .append(" description=").append(exit.getDescription());
                }
            } catch (Exception error) { out.append("\nexit_history_error=").append(error.getClass().getSimpleName()); }
        }
        return out.toString();
    }

    static String power(Context context) {
        String text = "elapsed_ms=" + SystemClock.elapsedRealtime() + "\nuptime_ms=" + SystemClock.uptimeMillis();
        try {
            PowerManager manager = context.getSystemService(PowerManager.class);
            return text + "\ninteractive=" + manager.isInteractive() + "\ndevice_idle=" + manager.isDeviceIdleMode()
                    + "\npower_save=" + manager.isPowerSaveMode()
                    + "\nbattery_optimization_exempt=" + manager.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Exception error) { return text + "\npower_query_error=" + error.getClass().getSimpleName(); }
    }
}
