package io.github.thesmallhancat.tetherback;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.VpnService;
import android.net.IpPrefix;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** TUN output relay; root routes it to USB and returns reply traffic via TUN ingress. */
final class PhoneTunnelRelay {
    private final ParcelFileDescriptor descriptor;
    private final PhonePacketGate gate;
    private final BiConsumer<PhoneTunnelRelay, String> failure;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private Thread pump;
    final String address;
    private volatile String underlyingDetails;
    private volatile long tlsClientHelloSplits;

    private PhoneTunnelRelay(ParcelFileDescriptor descriptor, String address, String underlyingDetails,
            BiConsumer<PhoneTunnelRelay, String> failure) {
        this.descriptor = descriptor;
        this.address = address;
        this.failure = failure;
        this.underlyingDetails = underlyingDetails;
        this.gate = new PhonePacketGate(address);
    }

    static PhoneTunnelRelay establish(VpnService service, String usbInterface, String usbAddress, String hotspotAddress,
            String dns, BiConsumer<PhoneTunnelRelay, String> failure) throws Exception {
        return establish(service, usbInterface, usbAddress, hotspotAddress, dns, null, failure);
    }

    static PhoneTunnelRelay establish(VpnService service, String usbInterface, String usbAddress, String hotspotAddress,
            String dns, Network preferredUnderlying, BiConsumer<PhoneTunnelRelay, String> failure) throws Exception {
        if (VpnService.prepare(service) != null) throw new SecurityException("请先确认系统 VPN 授权");
        String address = PhonePacketGate.chooseAddress(usbAddress, hotspotAddress);
        PhonePacketGate.parseAddress(dns);
        PendingIntent configure = PendingIntent.getActivity(service, 2,
                new Intent(service, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        VpnService.Builder builder = service.new Builder()
                .setSession("TetherBack")
                .setConfigureIntent(configure)
                .setMtu(1400)
                .addAddress(address, 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(dns)
                .setBlocking(false);
        ConnectivityManager manager = service.getSystemService(ConnectivityManager.class);
        Network usbNetwork = preferredUnderlying == null ? findUsbNetwork(manager, usbInterface) : preferredUnderlying;
        String underlyingInterface = usbInterface;
        if (preferredUnderlying != null) {
            NetworkCapabilities capabilities = manager == null ? null : manager.getNetworkCapabilities(preferredUnderlying);
            LinkProperties properties = manager == null ? null : manager.getLinkProperties(preferredUnderlying);
            if (capabilities == null || properties == null || properties.getInterfaceName() == null
                    || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                throw new IllegalStateException("兼容网络已断开，未创建手机 VPN");
            }
            underlyingInterface = properties.getInterfaceName();
        }
        String underlyingDetails = "VPN_UNDERLYING=USB_NETWORK_NOT_REGISTERED";
        if (usbNetwork != null) {
            // Legacy getActiveNetworkInfo() reports the VPN's underlying network.
            // A null underlying falls back to the system default, absent when
            // mobile data is off and USB tethering is a local network only.
            builder.setUnderlyingNetworks(new Network[] {usbNetwork});
            underlyingDetails = describeUnderlying(manager, usbNetwork, underlyingInterface)
                    + "\nVPN_UPSTREAM_MODE=" + (preferredUnderlying == null ? "USB_LOCAL" : "ETHERNET");
        }
        if (Build.VERSION.SDK_INT >= 33) {
            byte[] hotspot = PhonePacketGate.parseAddress(hotspotAddress);
            hotspot[3] = 0;
            // Hotspot clients remain directly reachable while public traffic
            // uses USB. This also keeps wireless debugging on the local link.
            builder.excludeRoute(new IpPrefix(InetAddress.getByAddress(hotspot), 24));
        }
        // No allowBypass/allowFamily(IPv6), no empty underlying-network array.
        // IPv6 is blocked by VpnService when only IPv4 is configured.
        ParcelFileDescriptor tunnel = builder.establish();
        if (tunnel == null) throw new SecurityException("VPN 授权已失效，请重新确认");
        try {
            return new PhoneTunnelRelay(tunnel, address, underlyingDetails, failure);
        } catch (RuntimeException error) {
            tunnel.close();
            throw error;
        }
    }

    @SuppressWarnings("deprecation")
    private static Network findUsbNetwork(ConnectivityManager manager, String usbInterface) {
        if (manager == null || usbInterface == null) return null;
        for (Network network : manager.getAllNetworks()) {
            LinkProperties properties = manager.getLinkProperties(network);
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            if (properties != null && capabilities != null
                    && usbInterface.equals(properties.getInterfaceName())
                    && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return network;
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static String describeUnderlying(ConnectivityManager manager, Network network, String usbInterface) {
        NetworkInfo info = manager.getNetworkInfo(network);
        return "VPN_UNDERLYING=" + network + "\nVPN_UNDERLYING_INTERFACE=" + usbInterface
                + "\nVPN_UNDERLYING_LEGACY_TYPE=" + (info == null ? "none" : info.getType())
                + "\nVPN_UNDERLYING_CONNECTED=" + (info != null && info.isConnected());
    }

    void start() {
        if (closed.get() || !running.compareAndSet(false, true)) throw new IllegalStateException("VPN 已停止或已运行");
        pump = new Thread(this::run, "usb-phone-tun");
        pump.setDaemon(true);
        pump.start();
    }

    boolean isRunning() { return running.get() && !closed.get(); }

    void updateUnderlying(ConnectivityManager manager, Network network, String iface) {
        underlyingDetails = describeUnderlying(manager, network, iface) + "\nVPN_UPSTREAM_MODE=ETHERNET";
    }

    String statistics() {
        return "VPN_ADDRESS=" + address + "\nVPN_PACKETS=" + gate.acceptedPackets
                + "\nVPN_BYTES=" + gate.acceptedBytes + "\nVPN_DROPS=" + gate.droppedPackets
                + "\nVPN_LOOP_DROPS=" + gate.loopDrops + "\nVPN_TLS_CLIENT_HELLO_SPLITS="
                + tlsClientHelloSplits + "\n" + underlyingDetails;
    }

    private void run() {
        String errorMessage = null;
        try {
            byte[] packet = new byte[65535];
            StructPollfd poll = new StructPollfd();
            poll.fd = descriptor.getFileDescriptor();
            StructPollfd[] polls = {poll};
            while (running.get()) {
                poll.events = (short) OsConstants.POLLIN;
                poll.revents = 0;
                int ready;
                try { ready = Os.poll(polls, 1000); }
                catch (ErrnoException error) {
                    if (error.errno == OsConstants.EINTR) continue;
                    throw error;
                }
                if (!running.get()) break;
                if (ready == 0) continue;
                if ((poll.revents & (OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL)) != 0) {
                    throw new IOException("手机 VPN 虚拟网卡已关闭");
                }
                if ((poll.revents & OsConstants.POLLIN) == 0) continue;
                int count;
                try { count = Os.read(poll.fd, packet, 0, packet.length); }
                catch (ErrnoException error) {
                    if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) continue;
                    throw error;
                }
                if (count == 0) throw new IOException("手机 VPN 已结束");
                int accepted = gate.accept(packet, count, System.nanoTime() / 1_000_000L);
                if (gate.loopDrops >= 8) throw new IOException("检测到 VPN 路由循环，已停止以保护网络");
                if (accepted == 0) continue;
                // A TUN write injects a new ingress packet. Root rules route it to
                // USB; raw OUTPUT NOTRACK avoids a null NAT binding on the first leg.
                TlsClientHelloSegmenter.Segments segments = TlsClientHelloSegmenter.split(packet, accepted);
                if (segments == null) {
                    writePacket(poll.fd, packet, accepted, poll, polls);
                } else {
                    writePacket(poll.fd, segments.first, segments.first.length, poll, polls);
                    writePacket(poll.fd, segments.second, segments.second.length, poll, polls);
                    tlsClientHelloSplits++;
                }
            }
        } catch (Exception error) {
            if (running.get()) errorMessage = "手机 VPN 转发失败：" + error.getClass().getSimpleName()
                    + " " + (error.getMessage() == null ? "" : error.getMessage());
        } finally {
            running.set(false);
            closeDescriptor();
        }
        if (errorMessage != null) failure.accept(this, errorMessage);
    }

    private void writePacket(FileDescriptor fd, byte[] packet, int length, StructPollfd poll,
            StructPollfd[] polls) throws Exception {
        for (int attempt = 0; attempt < 3 && running.get(); attempt++) {
            try {
                int written = Os.write(fd, packet, 0, length);
                if (written != length) throw new IOException("VPN 数据包写入不完整");
                return;
            } catch (ErrnoException error) {
                if (error.errno == OsConstants.EINTR) continue;
                if (error.errno != OsConstants.EAGAIN) throw error;
                poll.events = (short) OsConstants.POLLOUT;
                poll.revents = 0;
                Os.poll(polls, 1000);
            }
        }
        gate.droppedPackets++;
    }

    void requestStop() {
        running.set(false);
        Thread thread = pump;
        if (thread != null) thread.interrupt();
    }

    void stopAndWait() {
        requestStop();
        Thread thread = pump;
        if (thread != null && thread != Thread.currentThread()) {
            try { thread.join(1500); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        closeDescriptor();
    }

    private void closeDescriptor() {
        if (closed.compareAndSet(false, true)) {
            try { descriptor.close(); } catch (IOException ignored) {}
        }
    }
}
