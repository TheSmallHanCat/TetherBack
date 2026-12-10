import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Root helper that registers the USB upstream veth link as an Ethernet network
 * through the Android 17 (API 37) NetworkAgent API.
 *
 * This file deliberately avoids compile-time references to NetworkAgent and
 * NetworkProvider because public SDK36 does not expose those classes. The
 * device API surface is checked at runtime before any registration is tried.
 */
public final class UsbUpstreamNetworkAgent {
    private static final long PROBE_MILLIS = 2000L;
    private static final int MIN_SECONDS = 2;
    private static final int MAX_SECONDS = 600;
    private static final int LEGACY_ETHERNET = 9;
    private static final String AGENT_CLASS = "android.net.NetworkAgent";
    private static final String CONCRETE_AGENT_CLASS = "UsbUpstreamConcreteNetworkAgent";
    private static final String PROVIDER_CLASS = "android.net.NetworkProvider";
    private static final long MAX_SERVE_MILLIS = 28800L * 1000L;

    private UsbUpstreamNetworkAgent() {}

    public static void main(String[] args) {
        try {
            if (args.length == 1 && "probe".equals(args[0])) {
                runProbe();
                return;
            }
            if (args.length == 6 && "run".equals(args[0])) {
                runAgent(args[1], args[2], args[3], args[4], parseSeconds(args[5]));
                return;
            }
            if (args.length == 7 && "serve".equals(args[0])) {
                runServe(args[1], args[2], args[3], args[4], parseDeadline(args[5]), args[6]);
                return;
            }
            if (args.length == 3 && "probe-http".equals(args[0])) {
                probeHttp(Long.parseLong(args[1]), new URL(args[2]));
                return;
            }
            throw new IllegalArgumentException(
                    "usage: probe | run IFACE IPV4/CIDR GATEWAY DNS SECONDS"
                            + " | serve IFACE IPV4/CIDR GATEWAY DNS ABS_DEADLINE_UPTIME STATE_DIR"
                            + " | probe-http NETWORK_HANDLE URL");
        } catch (Throwable failure) {
            Throwable report = rootCause(failure);
            System.out.println("ERROR_CLASS=" + report.getClass().getName());
            System.out.println("ERROR_MESSAGE=" + clean(report.getMessage()));
            report.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static int parseSeconds(String value) {
        int seconds = Integer.parseInt(value);
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new IllegalArgumentException("seconds must be between 2 and 600");
        }
        return seconds;
    }

    private static long parseDeadline(String value) {
        long deadline = Long.parseLong(value);
        long now = SystemClock.elapsedRealtime() / 1000L;
        long remaining = deadline - now;
        if (remaining < 1L || remaining > 28800L) {
            throw new IllegalArgumentException("absolute deadline must have 1..28800 seconds remaining");
        }
        return deadline;
    }

    private static void runProbe() throws Exception {
        Session session = new Session(PROBE_MILLIS, false, false, true, null, null, null, null);
        Runtime.getRuntime().addShutdownHook(new Thread(session::close, "tetherback-upstream-shutdown"));
        try {
            session.start();
            System.out.println("PROBE=REGISTERED");
            Thread.sleep(PROBE_MILLIS);
            System.out.println("PROBE=READY");
        } finally {
            session.close();
        }
        if (!session.cleanupComplete) throw new IllegalStateException("probe cleanup incomplete");
        System.out.println("PROBE=UNREGISTERED");
    }

    private static void runAgent(String iface, String cidr, String gateway, String dns, int seconds)
            throws Exception {
        ParsedAddress address = ParsedAddress.parse(cidr);
        InetAddress gatewayAddress = ipv4(gateway);
        InetAddress dnsAddress = ipv4(dns);
        Session session = new Session(seconds * 1000L, true, true, true, iface, address, gatewayAddress, dnsAddress);
        Runtime.getRuntime().addShutdownHook(new Thread(session::close, "tetherback-upstream-shutdown"));
        try {
            session.start();
            System.out.println("NET_ID=" + session.networkId());
            System.out.println("NETWORK_HANDLE=" + session.networkHandle());
            System.out.println("READY=1");
            System.out.println("STARTED_AT_MS=" + System.currentTimeMillis());
            Thread.sleep(seconds * 1000L);
            System.out.println("DEADLINE_REACHED=1");
        } finally {
            session.close();
        }
        if (!session.cleanupComplete) throw new IllegalStateException("agent cleanup incomplete");
        System.out.println("CLEANUP=1");
    }

    private static void runServe(String iface, String cidr, String gateway, String dns,
            long deadline, String statePath) throws Exception {
        validateServeStatePath(statePath);
        File stateDir = new File(statePath);
        if (!stateDir.isDirectory()) throw new IllegalArgumentException("serve state directory is missing");
        ParsedAddress address = ParsedAddress.parse(cidr);
        InetAddress gatewayAddress = ipv4(gateway);
        InetAddress dnsAddress = ipv4(dns);
        Session session = new Session((deadline * 1000L) - SystemClock.elapsedRealtime(), true, false, false,
                iface, address, gatewayAddress, dnsAddress);
        Runtime.getRuntime().addShutdownHook(new Thread(session::close, "tetherback-upstream-shutdown"));
        try {
            session.start();
            if (session.networkHandle() <= 0L) throw new IllegalStateException("registered network handle unavailable");
            long readyUntil = Math.min(deadline * 1000L, SystemClock.elapsedRealtime() + 5000L);
            while (!session.networkPresent()) {
                if (SystemClock.elapsedRealtime() >= readyUntil) {
                    throw new IllegalStateException("registered network did not become visible");
                }
                Thread.sleep(100L);
            }
            writeServeInfo(stateDir, "ACTIVE", session, iface, cidr, gateway, dns, deadline, null);
            System.out.println("READY=1");
            while (true) {
                long now = SystemClock.elapsedRealtime() / 1000L;
                if (now >= deadline) {
                    session.close();
                    if (!session.cleanupComplete) throw new IllegalStateException("network cleanup incomplete");
                    writeServeInfo(stateDir, "IDLE", session, iface, cidr, gateway, dns, deadline, null);
                    System.out.println("UPSTREAM_STATE=IDLE");
                    return;
                }
                if (!session.networkPresent()) {
                    session.close();
                    writeServeInfo(stateDir, "ERROR", session, iface, cidr, gateway, dns, deadline,
                            "NETWORK_LOST");
                    throw new IllegalStateException("registered network disappeared");
                }
                Thread.sleep(Math.min(2000L, Math.max(250L, (deadline - now) * 1000L)));
            }
        } catch (Throwable failure) {
            session.close();
            try {
                writeServeInfo(stateDir, "ERROR", session, iface, cidr, gateway, dns, deadline,
                        failure.getClass().getSimpleName() + ":" + clean(failure.getMessage()));
            } catch (Throwable metadataFailure) {
                System.out.println("STATE_WRITE_ERROR=" + clean(metadataFailure.toString()));
            }
            if (failure instanceof Exception) throw (Exception) failure;
            if (failure instanceof Error) throw (Error) failure;
            throw new RuntimeException(failure);
        }
    }

    private static void validateServeStatePath(String value) {
        if (!"/data/user/0/io.github.thesmallhancat.tetherback/files/runtime/upstream".equals(value)
                && !"/data/data/io.github.thesmallhancat.tetherback/files/runtime/upstream".equals(value)) {
            throw new IllegalArgumentException("serve STATE_DIR is outside the private upstream state directory");
        }
    }

    private static void writeServeInfo(File directory, String state, Session session, String iface,
            String cidr, String gateway, String dns, long deadline, String error) throws Exception {
        File target = new File(directory, "agent.info");
        File temporary = new File(directory, ".agent.info." + android.os.Process.myPid() + ".tmp");
        long netId = -1L;
        long handle = -1L;
        try { handle = session.networkHandle(); } catch (Throwable ignored) {}
        try { netId = session.networkId(); } catch (Throwable ignored) {}
        StringBuilder text = new StringBuilder();
        text.append("UPSTREAM_STATE=").append(state).append('\n');
        text.append("UPSTREAM_NET_ID=").append(netId).append('\n');
        text.append("UPSTREAM_HANDLE=").append(handle).append('\n');
        text.append("UPSTREAM_IF=").append(iface).append('\n');
        text.append("UPSTREAM_IP=").append(cidr).append('\n');
        text.append("UPSTREAM_GATEWAY=").append(gateway).append('\n');
        text.append("UPSTREAM_DNS=").append(dns).append('\n');
        text.append("UPSTREAM_DEADLINE_UPTIME=").append(deadline).append('\n');
        if (error != null) text.append("UPSTREAM_ERROR=").append(clean(error)).append('\n');
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(text.toString().getBytes("UTF-8"));
            output.flush();
            output.getFD().sync();
        }
        if (!temporary.renameTo(target)) throw new IllegalStateException("cannot atomically commit agent.info");
    }

    private static void probeHttp(long handle, URL url) throws Exception {
        systemContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        Network network = Network.fromNetworkHandle(handle);
        System.out.println("NETWORK_HANDLE=" + handle);
        System.out.println("URL=" + url);
        URLConnection connection = network.openConnection(url);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        if (connection instanceof HttpURLConnection) {
            HttpURLConnection http = (HttpURLConnection) connection;
            try {
                http.setRequestMethod("GET");
                http.setInstanceFollowRedirects(false);
                System.out.println("HTTP_RESPONSE=" + http.getResponseCode());
            } finally { http.disconnect(); }
        } else {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), "UTF-8"))) {
                System.out.println("RESPONSE_LINE=" + clean(reader.readLine()));
            }
        }
        System.out.println("PROBE_HTTP=OK");
    }

    private static final class Session {
        private final long deadlineMillis;
        private final boolean connected;
        private final boolean trialMode;
        private final boolean restoreTrial;
        private final String iface;
        private final ParsedAddress address;
        private final InetAddress gateway;
        private final InetAddress dns;
        private final AtomicBoolean closed = new AtomicBoolean();
        volatile boolean cleanupComplete;
        private HandlerThread thread;
        private Handler handler;
        private Object connectivity;
        private Object provider;
        private Object agent;
        private Object network;
        private Object networkHandleValue;
        private int providerId = -1;

        Session(long deadlineMillis, boolean connected, boolean trialMode, boolean restoreTrial,
                String iface, ParsedAddress address,
                InetAddress gateway, InetAddress dns) {
            this.deadlineMillis = deadlineMillis;
            this.connected = connected;
            this.trialMode = trialMode;
            this.restoreTrial = restoreTrial;
            this.iface = iface;
            this.address = address;
            this.gateway = gateway;
            this.dns = dns;
        }

        void start() throws Exception {
            final Context context = systemContext();
            thread = new HandlerThread("tetherback-upstream-agent");
            thread.start();
            handler = new Handler(thread.getLooper());
            callOnHandler(() -> {
                setup(context);
                return null;
            }, 10000L);
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            boolean ok = !restoreTrial || restoreTrialUnderlying();
            if (handler != null) {
                try {
                    callOnHandler(() -> {
                        unregister();
                        return null;
                    }, 10000L);
                } catch (Throwable failure) {
                    ok = false;
                    System.out.println("CLEANUP_ERROR_CLASS=" + failure.getClass().getName());
                    System.out.println("CLEANUP_ERROR_MESSAGE=" + clean(failure.getMessage()));
                }
            }
            if (thread != null) {
                thread.quitSafely();
                try { thread.join(10000L); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            cleanupComplete = ok && agent == null && provider == null
                    && (thread == null || !thread.isAlive());
        }

        long networkHandle() throws Exception {
            Object handle = network == null ? networkHandleValue : invokeOptional(network, "getNetworkHandle");
            return handle instanceof Number ? ((Number) handle).longValue() : -1L;
        }

        int networkId() throws Exception {
            if (network == null) return -1;
            Object netId = invokeOptional(network, "getNetId");
            return netId instanceof Number ? ((Number) netId).intValue() : (int) (networkHandle() >>> 32);
        }

        boolean networkPresent() throws Exception {
            long handle = networkHandle();
            if (handle <= 0L || connectivity == null) return false;
            for (Network candidate : ((ConnectivityManager) connectivity).getAllNetworks()) {
                if (candidate != null && candidate.getNetworkHandle() == handle) return true;
            }
            return false;
        }

        private void setup(Context context) throws Exception {
            Class<?> providerClass = Class.forName(PROVIDER_CLASS);
            Class<?> agentClass = Class.forName(AGENT_CLASS);
            System.out.println("NETWORK_AGENT_ABSTRACT=" + Modifier.isAbstract(agentClass.getModifiers()));
            Class<?> implementationClass = agentClass;
            if (Modifier.isAbstract(agentClass.getModifiers())) implementationClass = Class.forName(CONCRETE_AGENT_CLASS);
            if (!agentClass.isAssignableFrom(implementationClass) || Modifier.isAbstract(implementationClass.getModifiers())) {
                throw new IllegalStateException("concrete NetworkAgent implementation is unavailable");
            }
            connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivity == null) throw new IllegalStateException("ConnectivityManager unavailable");
            provider = providerClass.getConstructor(Context.class, Looper.class, String.class)
                    .newInstance(context, thread.getLooper(), "tetherback-upstream-provider");
            providerId = ((Number) invokeRequired(connectivity, "registerNetworkProvider", provider)).intValue();

            NetworkCapabilities capabilities = capabilities(connected);
            System.out.println("CAPABILITIES=" + capabilities);
            LinkProperties properties = connected
                    ? linkProperties(iface, address, gateway, dns)
                    : new LinkProperties();
            Object score = networkScore(trialMode);
            Object config = agentConfig();
            Constructor<?> constructor = findAgentConstructor(implementationClass, providerClass);
            System.out.println("NETWORK_AGENT_IMPLEMENTATION=" + implementationClass.getName());
            agent = constructor.newInstance(context, thread.getLooper(), "tetherback-upstream-agent",
                    capabilities, properties, score, config, provider);
            invokeOptional(agent, "setLegacyExtraInfo", "tetherback-usb-upstream");
            invokeRequired(agent, "register");
            if (connected) invokeRequired(agent, "markConnected");
            Object networkResult = invokeOptional(agent, "getNetwork");
            if (networkResult != null) network = networkResult;
            if (network == null) networkHandleValue = invokeOptional(agent, "getNetworkHandle");
        }

        private void unregister() throws Exception {
            Exception error = null;
            if (agent != null) {
                try {
                    invokeRequired(agent, "unregister");
                    agent = null;
                } catch (Exception failure) { error = failure; }
            }
            if (connectivity != null && provider != null) {
                try {
                    invokeRequired(connectivity, "unregisterNetworkProvider", provider);
                    provider = null;
                } catch (Exception failure) {
                    if (error == null) error = failure;
                    else error.addSuppressed(failure);
                }
            }
            if (error != null) throw error;
        }

        private <T> T callOnHandler(Callable<T> callable, long timeout) throws Exception {
            final Holder<T> holder = new Holder<>();
            final CountDownLatch done = new CountDownLatch(1);
            if (!handler.post(() -> {
                try { holder.value = callable.call(); }
                catch (Throwable failure) { holder.failure = failure; }
                finally { done.countDown(); }
            })) throw new IllegalStateException("handler rejected operation");
            if (!done.await(timeout, TimeUnit.MILLISECONDS)) throw new IllegalStateException("handler operation timed out");
            if (holder.failure != null) {
                if (holder.failure instanceof Exception) throw (Exception) holder.failure;
                if (holder.failure instanceof Error) throw (Error) holder.failure;
                throw new RuntimeException(holder.failure);
            }
            return holder.value;
        }
    }

    private static final class Holder<T> {
        T value;
        Throwable failure;
    }

    private static NetworkCapabilities capabilities(boolean connected) throws Exception {
        NetworkCapabilities result = new NetworkCapabilities();
        add(result, "addTransportType", NetworkCapabilities.TRANSPORT_ETHERNET);
        if (connected) {
            add(result, "addCapability", NetworkCapabilities.NET_CAPABILITY_INTERNET);
            add(result, "addCapability", NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED);
            add(result, "addCapability", NetworkCapabilities.NET_CAPABILITY_TRUSTED);
            String[] stableCapabilities = {"NET_CAPABILITY_NOT_VCN_MANAGED",
                    "NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED", "NET_CAPABILITY_NOT_SUSPENDED",
                    "NET_CAPABILITY_NOT_CONGESTED", "NET_CAPABILITY_NOT_ROAMING",
                    "NET_CAPABILITY_NOT_VPN"};
            for (String name : stableCapabilities) {
                add(result, "addCapability", NetworkCapabilities.class.getField(name).getInt(null));
            }
        }
        return result;
    }

    private static LinkProperties linkProperties(String iface, ParsedAddress address,
            InetAddress gateway, InetAddress dns) throws Exception {
        LinkProperties result = new LinkProperties();
        result.setInterfaceName(iface);
        result.setMtu(1400);
        Object linkAddress = newInstance("android.net.LinkAddress",
                new Class<?>[]{InetAddress.class, int.class}, address.address, address.prefixLength);
        result.setLinkAddresses(Collections.singletonList((android.net.LinkAddress) linkAddress));
        result.addRoute((android.net.RouteInfo) routeInfo(
                new IpPrefix(address.address, address.prefixLength), null, iface));
        IpPrefix prefix = new IpPrefix(InetAddress.getByName("0.0.0.0"), 0);
        Object route = routeInfo(prefix, gateway, iface);
        result.addRoute((android.net.RouteInfo) route);
        result.setDnsServers(Collections.singletonList(dns));
        return result;
    }

    private static Object routeInfo(IpPrefix prefix, InetAddress gateway, String iface) throws Exception {
        Class<?> routeClass = Class.forName("android.net.RouteInfo");
        for (Constructor<?> constructor : routeClass.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 3 && types[0] == IpPrefix.class
                    && types[1] == InetAddress.class && types[2] == String.class) {
                try { constructor.setAccessible(true); } catch (RuntimeException ignored) {}
                return constructor.newInstance(prefix, gateway, iface);
            }
        }
        throw new NoSuchMethodException("RouteInfo(IpPrefix,InetAddress,String)");
    }

    private static Object networkScore(boolean trialMode) throws Exception {
        Class<?> builderClass = Class.forName("android.net.NetworkScore$Builder");
        Object builder = builderClass.getConstructor().newInstance();
        invokeRequired(builder, "setLegacyInt", 60);
        if (trialMode) {
            int testReason = classFor("android.net.NetworkScore").getField("KEEP_CONNECTED_FOR_TEST").getInt(null);
            invokeRequired(builder, "setKeepConnectedReason", testReason);
        } else {
            int noneReason = classFor("android.net.NetworkScore").getField("KEEP_CONNECTED_NONE").getInt(null);
            invokeRequired(builder, "setKeepConnectedReason", noneReason);
        }
        return invokeRequired(builder, "build");
    }

    private static Object agentConfig() throws Exception {
        Class<?> builderClass = Class.forName("android.net.NetworkAgentConfig$Builder");
        Object builder = builderClass.getConstructor().newInstance();
        invokeRequired(builder, "setLegacyType", LEGACY_ETHERNET);
        invokeRequired(builder, "setLegacyTypeName", "ETHERNET");
        invokeRequired(builder, "setLegacyExtraInfo", "tetherback-usb-upstream");
        return invokeRequired(builder, "build");
    }

    private static Constructor<?> findAgentConstructor(Class<?> agentClass, Class<?> providerClass)
            throws NoSuchMethodException {
        Class<?> caps = NetworkCapabilities.class;
        Class<?> links = LinkProperties.class;
        Class<?> score = classFor("android.net.NetworkScore");
        Class<?> config = classFor("android.net.NetworkAgentConfig");
        for (Constructor<?> constructor : agentClass.getConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 8 && types[0] == Context.class && types[1] == Looper.class
                    && types[2] == String.class && types[3] == caps && types[4] == links
                    && types[5] == score && types[6] == config && types[7] == providerClass) {
                return constructor;
            }
        }
        throw new NoSuchMethodException("public NetworkAgent 8-argument constructor");
    }

    private static Context systemContext() throws Exception {
        if (Looper.myLooper() == null) Looper.prepare();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Method systemMain = activityThread.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        Object context = getSystemContext.invoke(thread);
        if (!(context instanceof Context)) throw new IllegalStateException("system Context unavailable");
        return (Context) context;
    }

    private static boolean restoreTrialUnderlying() {
        String state = System.getProperty("urt.trial.state", "");
        if (state.isEmpty()) return true;
        if (!state.matches("/data/local/tmp/urt-uptrial-[0-9a-f]{6}")) return false;
        try {
            Process process = new ProcessBuilder("/system/bin/sh", state + "/engine.sh",
                    "restore-vpn", state).redirectErrorStream(true)
                    .redirectOutput(new java.io.File(state, "helper-restore.log")).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                System.out.println("VPN_RESTORE=TIMEOUT");
                return false;
            }
            System.out.println("VPN_RESTORE_EXIT=" + process.exitValue());
            return process.exitValue() == 0;
        } catch (Exception failure) {
            System.out.println("VPN_RESTORE_ERROR=" + clean(failure.toString()));
            return false;
        }
    }

    private static Class<?> classFor(String name) throws NoSuchMethodException {
        try { return Class.forName(name); }
        catch (ClassNotFoundException failure) { throw new NoSuchMethodException(name); }
    }

    private static void add(Object receiver, String method, int value) throws Exception {
        invokeRequired(receiver, method, value);
    }

    private static Object newInstance(String name, Class<?>[] types, Object... args) throws Exception {
        Class<?> type = Class.forName(name);
        Constructor<?> constructor = type.getDeclaredConstructor(types);
        try { constructor.setAccessible(true); } catch (RuntimeException ignored) {}
        return constructor.newInstance(args);
    }

    private static Object invokeRequired(Object receiver, String name, Object... args) throws Exception {
        Method method = findMethod(receiver.getClass(), name, args);
        if (method == null) throw new NoSuchMethodException(receiver.getClass().getName() + "." + name);
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            throwAsException(failure.getCause());
            return null;
        }
    }

    private static Object invokeOptional(Object receiver, String name, Object... args) throws Exception {
        if (receiver == null) return null;
        Method method = findMethod(receiver.getClass(), name, args);
        if (method == null) return null;
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            throwAsException(failure.getCause());
            return null;
        }
    }

    private static void throwAsException(Throwable failure) throws Exception {
        if (failure instanceof Exception) throw (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        throw new RuntimeException(failure);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Method findMethod(Class<?> type, String name, Object[] args) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getParameterTypes().length != args.length) continue;
                Class<?>[] parameters = method.getParameterTypes();
                boolean matches = true;
                for (int i = 0; i < parameters.length; i++) {
                    if (!box(parameters[i]).isInstance(args[i])) { matches = false; break; }
                }
                if (!matches) continue;
                try { method.setAccessible(true); } catch (RuntimeException ignored) {}
                return method;
            }
        }
        return null;
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == char.class) return Character.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        return type;
    }

    private static InetAddress ipv4(String value) throws Exception {
        InetAddress address = InetAddress.getByName(value);
        if (address.getAddress().length != 4 || !address.getHostAddress().equals(value)) {
            throw new IllegalArgumentException("IPv4 literal required: " + value);
        }
        return address;
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
    }

    private static final class ParsedAddress {
        final InetAddress address;
        final int prefixLength;

        private ParsedAddress(InetAddress address, int prefixLength) {
            this.address = address;
            this.prefixLength = prefixLength;
        }

        static ParsedAddress parse(String value) throws Exception {
            int slash = value.indexOf('/');
            if (slash <= 0 || slash != value.lastIndexOf('/')) throw new IllegalArgumentException("IPv4/CIDR required");
            InetAddress address = ipv4(value.substring(0, slash));
            int prefix = Integer.parseInt(value.substring(slash + 1));
            if (prefix < 0 || prefix > 32) throw new IllegalArgumentException("CIDR prefix must be 0..32");
            return new ParsedAddress(address, prefix);
        }
    }
}
