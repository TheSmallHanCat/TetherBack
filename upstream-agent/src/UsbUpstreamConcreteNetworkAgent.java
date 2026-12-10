import android.content.Context;
import android.net.LinkProperties;
import android.net.NetworkAgent;
import android.net.NetworkAgentConfig;
import android.net.NetworkCapabilities;
import android.net.NetworkProvider;
import android.net.NetworkScore;
import android.os.Looper;

/** Concrete shell for the API37 abstract NetworkAgent; runtime behavior stays in the helper. */
public final class UsbUpstreamConcreteNetworkAgent extends NetworkAgent {
    public UsbUpstreamConcreteNetworkAgent(Context context, Looper looper, String logTag,
            NetworkCapabilities capabilities, LinkProperties linkProperties, NetworkScore score,
            NetworkAgentConfig config, NetworkProvider provider) {
        super(context, looper, logTag, capabilities, linkProperties, score, config, provider);
    }
}
