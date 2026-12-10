package android.net;

import android.content.Context;
import android.os.Looper;

public abstract class NetworkAgent {
    public NetworkAgent(Context context, Looper looper, String logTag,
            NetworkCapabilities capabilities, LinkProperties linkProperties, NetworkScore score,
            NetworkAgentConfig config, NetworkProvider provider) {}
    public void register() {}
    public void markConnected() {}
    public void unregister() {}
    public Network getNetwork() { return null; }
    public long getNetworkHandle() { return -1L; }
    public void setLegacyExtraInfo(String value) {}
}
