package com.senlink.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.DnsResolver;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.CommandClient;
import io.nekohasekai.libbox.CommandClientHandler;
import io.nekohasekai.libbox.CommandClientOptions;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.ConnectionEvents;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.ExchangeContext;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.LogIterator;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.OutboundGroupItemIterator;
import io.nekohasekai.libbox.OutboundGroupIterator;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.RoutePrefix;
import io.nekohasekai.libbox.RoutePrefixIterator;
import io.nekohasekai.libbox.SetupOptions;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StatusMessage;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.SystemProxyStatus;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

/** sing-box core (libbox) hosted in an Android VpnService. Self-use client. */
public class SenLinkVpnService extends VpnService implements PlatformInterface, CommandServerHandler {
    public static final String ACTION_START = "com.senlink.app.START";
    public static final String ACTION_STOP = "com.senlink.app.STOP";
    public static final String EXTRA_CONFIG = "config";
    public static final String EXTRA_NAME = "name";
    private static final String TAG = "SenLinkVpn";
    private static final String CHANNEL = "senlink-vpn";

    private static boolean libboxSetupDone = false;
    private static volatile SenLinkVpnService instance;

    /** Protect a socket from the TUN (latency core node dials). */
    static boolean protectFd(int fd) {
        SenLinkVpnService s = instance;
        return s != null && s.protect(fd);
    }

    /** Protect a Java socket from the TUN (direct TCP latency probes). */
    static boolean protectSocket(java.net.Socket socket) {
        SenLinkVpnService s = instance;
        return s != null && s.protect(socket);
    }

    /** Underlying (non-VPN) default network tracked by the callback. */
    static Network currentDefaultNetwork() {
        SenLinkVpnService s = instance;
        return s != null ? s.defaultNetwork : null;
    }
    private CommandServer commandServer;
    private CommandClient commandClient;
    private ParcelFileDescriptor tunFd;
    private volatile Network defaultNetwork;
    private volatile InterfaceUpdateListener interfaceListener;
    private ConnectivityManager.NetworkCallback networkCallback;
    private String nodeName = "";

    // ---------- lifecycle ----------

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopCore("已断开");
            stopSelf();
            return START_NOT_STICKY;
        }
        String config = intent != null ? intent.getStringExtra(EXTRA_CONFIG) : null;
        nodeName = intent != null && intent.getStringExtra(EXTRA_NAME) != null
            ? intent.getStringExtra(EXTRA_NAME) : "";
        startForeground(1, buildNotification("连接中…"));
        if (config == null) {
            sendEvent("error", "缺少配置");
            stopSelf();
            return START_NOT_STICKY;
        }
        new Thread(() -> { copyRuleSets(); startCore(config); }, "senlink-core").start();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        IBinder binder = super.onBind(intent);
        return binder;
    }

    @Override public void onRevoke() {
        stopCore("VPN 被系统撤销");
        stopSelf();
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        stopCore(null);
        super.onDestroy();
    }


    private void copyRuleSets() {
        File working = getExternalFilesDir(null);
        if (working == null) working = getFilesDir();
        for (String name : new String[]{"geosite-cn.srs", "geoip-cn.srs"}) {
            try (java.io.InputStream in = getAssets().open("rulesets/" + name);
                 java.io.OutputStream out = new java.io.FileOutputStream(new File(working, name))) {
                byte[] buf = new byte[16384]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (Exception e) {
                Log.w(TAG, "copy ruleset " + name, e);
            }
        }
    }

    private synchronized void startCore(String config) {
        try {
            setupLibbox();
            Libbox.checkConfig(config);
            startNetworkMonitor();
            if (commandServer == null) {
                commandServer = Libbox.newCommandServer(this, this);
                commandServer.start();
            }
            commandServer.startOrReloadService(config, new OverrideOptions());
            startStatusClient();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(1, buildNotification("已连接 " + nodeName));
            sendEvent("connected", null);
        } catch (Exception e) {
            Log.e(TAG, "startCore", e);
            StringBuilder sb = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (sb.length() > 0) sb.append(" <- ");
                sb.append(t.getMessage() != null ? t.getMessage() : t.toString());
            }
            sendEvent("error", sb.toString());
            stopCore(null);
            stopSelf();
        }
    }

    private synchronized void stopCore(String message) {
        try { if (commandClient != null) commandClient.disconnect(); } catch (Exception ignored) {}
        commandClient = null;
        try { if (commandServer != null) commandServer.closeService(); } catch (Exception ignored) {}
        try { if (commandServer != null) commandServer.close(); } catch (Exception ignored) {}
        commandServer = null;
        stopNetworkMonitor();
        if (tunFd != null) {
            try { tunFd.close(); } catch (Exception ignored) {}
            tunFd = null;
        }
        if (message != null) sendEvent("disconnected", message);
    }

    private void setupLibbox() throws Exception {
        ensureLibboxSetup(this);
    }

    static synchronized void ensureLibboxSetup(android.content.Context ctx)
            throws Exception {
        if (libboxSetupDone) return;
        File base = ctx.getFilesDir();
        File working = ctx.getExternalFilesDir(null);
        if (working == null) working = base;
        SetupOptions options = new SetupOptions();
        options.setBasePath(base.getAbsolutePath());
        options.setWorkingPath(working.getAbsolutePath());
        options.setTempPath(ctx.getCacheDir().getAbsolutePath());
        options.setFixAndroidStack(true);
        options.setCommandServerListenPort(0);
        options.setCommandServerSecret("");
        options.setLogMaxLines(3000);
        options.setDebug(false);
        options.setCrashReportSource("SenLink");
        options.setAppVersion("117");
        options.setAppMarketingVersion("1.0.1");
        options.setPlatformMetadata("{}");
        Libbox.setup(options);
        libboxSetupDone = true;
        Log.i(TAG, "libbox " + Libbox.version());
    }

    private void startStatusClient() {
        try { if (commandClient != null) commandClient.disconnect(); } catch (Exception ignored) {}
        commandClient = null;
        try {
            CommandClientOptions options = new CommandClientOptions();
            options.addCommand(Libbox.CommandStatus);
            options.addCommand(Libbox.CommandLog);
            options.setStatusInterval(1000L * 1000 * 1000);
            commandClient = Libbox.newCommandClient(new StatusHandler(), options);
            commandClient.connect();
        } catch (Exception e) {
            Log.w(TAG, "status client", e);
        }
    }

    private class StatusHandler implements CommandClientHandler {
        public void connected() {}
        public void disconnected(String message) {}
        public void setDefaultLogLevel(int level) {}
        public void clearLogs() {}
        public void writeLogs(LogIterator logs) {
            while (logs.hasNext()) {
                io.nekohasekai.libbox.LogEntry entry = logs.next();
                String msg = entry.getMessage();
                if (msg != null && !msg.isEmpty()) {
                    try {
                        JSONObject ev = new JSONObject();
                        ev.put("type", "log");
                        ev.put("message", msg);
                        ev.put("level", entry.getLevel() >= 3 ? "warn" : "info");
                        MainActivity.sendNativeEvent(ev.toString());
                    } catch (Exception ignored) {}
                }
            }
        }
        public void writeStatus(StatusMessage status) {
            try {
                JSONObject ev = new JSONObject();
                ev.put("type", "traffic");
                ev.put("up", status.getUplinkTotal());
                ev.put("down", status.getDownlinkTotal());
                ev.put("upRate", status.getUplink());
                ev.put("downRate", status.getDownlink());
                MainActivity.sendNativeEvent(ev.toString());
            } catch (Exception ignored) {}
        }
        public void writeGroups(OutboundGroupIterator groups) {}
        public void writeOutbounds(OutboundGroupItemIterator outbounds) {}
        public void initializeClashMode(StringIterator modeList, String currentMode) {}
        public void updateClashMode(String newMode) {}
        public void writeConnectionEvents(ConnectionEvents events) {}
    }

    private void sendEvent(String type, String message) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            if (message != null) ev.put("message", message);
            MainActivity.sendNativeEvent(ev.toString());
        } catch (Exception ignored) {}
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "SenLink VPN", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        return builder.setContentTitle("SenLink")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    // ---------- default network monitor ----------

    private void startNetworkMonitor() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        Network active = cm.getActiveNetwork();
        if (active != null && !isVpn(cm, active)) defaultNetwork = active;
        if (networkCallback != null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                ConnectivityManager c = getSystemService(ConnectivityManager.class);
                if (c != null && !isVpn(c, network)) {
                    defaultNetwork = network;
                    notifyInterfaceUpdate();
                }
            }
            @Override public void onLost(Network network) {
                if (network.equals(defaultNetwork)) {
                    defaultNetwork = null;
                    notifyInterfaceUpdate();
                }
            }
        };
        NetworkRequest request = new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build();
        cm.registerNetworkCallback(request, networkCallback);
    }

    private void stopNetworkMonitor() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null && networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
        }
        networkCallback = null;
    }

    private boolean isVpn(ConnectivityManager cm, Network network) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        return caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private void notifyInterfaceUpdate() {
        InterfaceUpdateListener listener = interfaceListener;
        if (listener == null) return;
        Network network = defaultNetwork;
        if (network == null) {
            listener.updateDefaultInterface("", -1, false, false);
            return;
        }
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        LinkProperties lp = cm != null ? cm.getLinkProperties(network) : null;
        String name = lp != null ? lp.getInterfaceName() : null;
        if (name == null) return;
        int index = -1;
        try {
            NetworkInterface ni = NetworkInterface.getByName(name);
            if (ni != null) index = ni.getIndex();
        } catch (Exception ignored) {}
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        boolean expensive = caps != null
            && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        listener.updateDefaultInterface(name, index, expensive, false);
    }

    // ---------- PlatformInterface ----------

    public boolean usePlatformAutoDetectInterfaceControl() { return true; }

    public void autoDetectInterfaceControl(int fd) { protect(fd); }

    public int openTun(TunOptions options) throws Exception {
        if (prepare(this) != null) throw new Exception("android: missing vpn permission");
        Builder builder = new Builder()
            .setSession("SenLink")
            .setMtu(options.getMTU());
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false);

        List<RoutePrefix> inet4 = drain(options.getInet4Address());
        List<RoutePrefix> inet6 = drain(options.getInet6Address());
        for (RoutePrefix a : inet4) builder.addAddress(a.address(), a.prefix());
        for (RoutePrefix a : inet6) builder.addAddress(a.address(), a.prefix());

        if (options.getAutoRoute()) {
            String dnsMode = options.getDNSMode() != null ? options.getDNSMode().getValue() : "";
            if (!Libbox.DNSModeDisabled.equals(dnsMode)) {
                for (String dns : drainStrings(options.getDNSServerAddress())) {
                    builder.addDnsServer(dns);
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                List<RoutePrefix> r4 = drain(options.getInet4RouteAddress());
                if (!r4.isEmpty()) {
                    for (RoutePrefix a : r4) builder.addRoute(toIpPrefix(a));
                } else if (!inet4.isEmpty()) {
                    builder.addRoute("0.0.0.0", 0);
                }
                List<RoutePrefix> r6 = drain(options.getInet6RouteAddress());
                if (!r6.isEmpty()) {
                    for (RoutePrefix a : r6) builder.addRoute(toIpPrefix(a));
                } else if (!inet6.isEmpty()) {
                    builder.addRoute("::", 0);
                }
                for (RoutePrefix a : drain(options.getInet4RouteExcludeAddress())) {
                    builder.excludeRoute(toIpPrefix(a));
                }
                for (RoutePrefix a : drain(options.getInet6RouteExcludeAddress())) {
                    builder.excludeRoute(toIpPrefix(a));
                }
            } else {
                for (RoutePrefix a : drain(options.getInet4RouteRange())) {
                    builder.addRoute(a.address(), a.prefix());
                }
                for (RoutePrefix a : drain(options.getInet6RouteRange())) {
                    builder.addRoute(a.address(), a.prefix());
                }
            }
            for (String pkg : drainStrings(options.getIncludePackage())) {
                try { builder.addAllowedApplication(pkg); }
                catch (PackageManager.NameNotFoundException ignored) {}
            }
            for (String pkg : drainStrings(options.getExcludePackage())) {
                try { builder.addDisallowedApplication(pkg); }
                catch (PackageManager.NameNotFoundException ignored) {}
            }
        }
        ParcelFileDescriptor pfd = builder.establish();
        if (pfd == null) throw new Exception("android: vpn not prepared or revoked");
        tunFd = pfd;
        return pfd.getFd();
    }

    private IpPrefix toIpPrefix(RoutePrefix a) throws Exception {
        return new IpPrefix(InetAddress.getByName(a.address()), a.prefix());
    }

    private List<RoutePrefix> drain(RoutePrefixIterator it) {
        List<RoutePrefix> list = new ArrayList<>();
        if (it != null) while (it.hasNext()) list.add(it.next());
        return list;
    }

    private List<String> drainStrings(StringIterator it) {
        List<String> list = new ArrayList<>();
        if (it != null) while (it.hasNext()) list.add(it.next());
        return list;
    }

    private StringIterator stringIterator(final List<String> items) {
        return new StringIterator() {
            private int i = 0;
            public boolean hasNext() { return i < items.size(); }
            public int len() { return items.size(); }
            public String next() { return items.get(i++); }
        };
    }

    public NetworkInterfaceIterator getInterfaces() throws Exception {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        List<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
        if (cm != null) {
            List<NetworkInterface> javaIfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (Network network : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(network);
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (lp == null || caps == null || lp.getInterfaceName() == null) continue;
                String name = lp.getInterfaceName();
                NetworkInterface ni = null;
                for (NetworkInterface candidate : javaIfaces) {
                    if (candidate.getName().equals(name)) { ni = candidate; break; }
                }
                if (ni == null) continue;
                io.nekohasekai.libbox.NetworkInterface iface =
                    new io.nekohasekai.libbox.NetworkInterface();
                iface.setIndex(ni.getIndex());
                try { iface.setMTU(ni.getMTU()); } catch (Exception ignored) {}
                iface.setName(name);
                List<String> addresses = new ArrayList<>();
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    String host = addr instanceof Inet6Address
                        ? Inet6Address.getByAddress(addr.getAddress()).getHostAddress()
                        : addr.getHostAddress();
                    addresses.add(host + "/" + ia.getNetworkPrefixLength());
                }
                iface.setAddresses(stringIterator(addresses));
                int flags = 0;
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    flags |= OsConstants.IFF_UP | OsConstants.IFF_RUNNING;
                }
                if (ni.isLoopback()) flags |= OsConstants.IFF_LOOPBACK;
                if (ni.isPointToPoint()) flags |= OsConstants.IFF_POINTOPOINT;
                if (ni.supportsMulticast()) flags |= OsConstants.IFF_MULTICAST;
                iface.setFlags(flags);
                int type = Libbox.InterfaceTypeOther;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = Libbox.InterfaceTypeWIFI;
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = Libbox.InterfaceTypeCellular;
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = Libbox.InterfaceTypeEthernet;
                iface.setType(type);
                List<String> dns = new ArrayList<>();
                for (InetAddress d : lp.getDnsServers()) {
                    if (d.getHostAddress() != null) dns.add(d.getHostAddress());
                }
                iface.setDNSServer(stringIterator(dns));
                List<String> gateways = new ArrayList<>();
                for (android.net.RouteInfo route : lp.getRoutes()) {
                    if (route.isDefaultRoute() && route.getGateway() != null
                            && !route.getGateway().isAnyLocalAddress()
                            && route.getGateway().getHostAddress() != null) {
                        gateways.add(route.getGateway().getHostAddress());
                    }
                }
                iface.setGateway(stringIterator(gateways));
                iface.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
                result.add(iface);
            }
        }
        final List<io.nekohasekai.libbox.NetworkInterface> items = result;
        return new NetworkInterfaceIterator() {
            private int i = 0;
            public boolean hasNext() { return i < items.size(); }
            public io.nekohasekai.libbox.NetworkInterface next() { return items.get(i++); }
        };
    }

    public void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        interfaceListener = listener;
        notifyInterfaceUpdate();
    }

    public void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        if (interfaceListener == listener) interfaceListener = null;
    }

    public ConnectionOwner findConnectionOwner(int ipProtocol, String sourceAddress,
            int sourcePort, String destinationAddress, int destinationPort) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new Exception("android: not supported");
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        int uid = cm.getConnectionOwnerUid(ipProtocol,
            new InetSocketAddress(sourceAddress, sourcePort),
            new InetSocketAddress(destinationAddress, destinationPort));
        if (uid == Process.INVALID_UID) throw new Exception("android: connection owner not found");
        String[] packages = getPackageManager().getPackagesForUid(uid);
        ConnectionOwner owner = new ConnectionOwner();
        owner.setUserId(uid);
        owner.setUserName(packages != null && packages.length > 0 ? packages[0] : "");
        owner.setProcessPath("");
        List<String> names = new ArrayList<>();
        if (packages != null) Collections.addAll(names, packages);
        owner.setAndroidPackageNames(stringIterator(names));
        return owner;
    }

    public LocalDNSTransport localDNSTransport() {
        return new LocalDNSTransport() {
            public boolean raw() { return Build.VERSION.SDK_INT >= 29; }

            public void exchange(final ExchangeContext ctx, byte[] message) throws Exception {
                Network network = defaultNetwork;
                if (network == null || Build.VERSION.SDK_INT < 29) {
                    throw new Exception("missing default interface");
                }
                final CountDownLatch latch = new CountDownLatch(1);
                DnsResolver.getInstance().rawQuery(network, message,
                    DnsResolver.FLAG_NO_RETRY, Runnable::run, new CancellationSignal(),
                    new DnsResolver.Callback<byte[]>() {
                        public void onAnswer(byte[] answer, int rcode) {
                            if (rcode == 0) ctx.rawSuccess(answer);
                            else ctx.errorCode(rcode);
                            latch.countDown();
                        }
                        public void onError(DnsResolver.DnsException error) {
                            ctx.errorCode(2);
                            latch.countDown();
                        }
                    });
                if (!latch.await(10, TimeUnit.SECONDS)) ctx.errorCode(2);
            }

            public void lookup(final ExchangeContext ctx, String networkName, String domain)
                    throws Exception {
                Network network = defaultNetwork;
                if (network == null) throw new Exception("missing default interface");
                if (Build.VERSION.SDK_INT >= 29) {
                    int type = networkName.endsWith("4") ? DnsResolver.TYPE_A
                        : networkName.endsWith("6") ? DnsResolver.TYPE_AAAA : 0;
                    final CountDownLatch latch = new CountDownLatch(1);
                    DnsResolver.Callback<Collection<InetAddress>> callback =
                        new DnsResolver.Callback<Collection<InetAddress>>() {
                            public void onAnswer(Collection<InetAddress> answer, int rcode) {
                                if (rcode == 0) {
                                    StringBuilder sb = new StringBuilder();
                                    for (InetAddress a : answer) {
                                        if (a.getHostAddress() != null) {
                                            if (sb.length() > 0) sb.append("\n");
                                            sb.append(a.getHostAddress());
                                        }
                                    }
                                    ctx.success(sb.toString());
                                } else {
                                    ctx.errorCode(rcode);
                                }
                                latch.countDown();
                            }
                            public void onError(DnsResolver.DnsException error) {
                                ctx.errorCode(2);
                                latch.countDown();
                            }
                        };
                    if (type != 0) {
                        DnsResolver.getInstance().query(network, domain, type,
                            DnsResolver.FLAG_NO_RETRY, Runnable::run, new CancellationSignal(), callback);
                    } else {
                        DnsResolver.getInstance().query(network, domain,
                            DnsResolver.FLAG_NO_RETRY, Runnable::run, new CancellationSignal(), callback);
                    }
                    if (!latch.await(10, TimeUnit.SECONDS)) ctx.errorCode(2);
                } else {
                    InetAddress[] all = network.getAllByName(domain);
                    StringBuilder sb = new StringBuilder();
                    for (InetAddress a : all) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(a.getHostAddress());
                    }
                    ctx.success(sb.toString());
                }
            }
        };
    }

    public boolean underNetworkExtension() { return false; }
    public boolean underAppStore() { return false; }
    public boolean includeAllNetworks() { return false; }
    public void clearDNSCache() {}
    public WIFIState readWIFIState() { return new WIFIState("", ""); }
    public void sendNotification(io.nekohasekai.libbox.Notification notification) {}
    public void cancelNotification(String identifier, int typeID) {}
    public void startNeighborMonitor(NeighborUpdateListener listener) {}
    public void closeNeighborMonitor(NeighborUpdateListener listener) {}
    public void registerMyInterface(String name) {}
    public boolean usePlatformShell() { return false; }
    public void checkPlatformShell() throws Exception { throw new Exception("not supported"); }
    public ShellSession openShellSession(PlatformUser user, String command,
            StringIterator environ, String term, int rows, int cols) throws Exception {
        throw new Exception("not supported");
    }
    public PlatformUser lookupUser(String username) throws Exception {
        throw new Exception("not supported");
    }
    public String lookupSFTPServer() throws Exception { throw new Exception("not supported"); }
    public String readSystemSSHHostKey() throws Exception { throw new Exception("not supported"); }
    public String tailscaleHostname() { return ""; }
    public boolean usePlatformBridge() { return false; }
    public BridgeSession createBridge(BridgeOptions options) throws Exception {
        throw new Exception("not supported");
    }

    // ---------- CommandServerHandler ----------

    public void serviceStop() {
        stopCore("已断开");
        stopSelf();
    }

    public void serviceReload() {}

    public SystemProxyStatus getSystemProxyStatus() {
        SystemProxyStatus status = new SystemProxyStatus();
        status.setAvailable(false);
        status.setEnabled(false);
        return status;
    }

    public void setSystemProxyEnabled(boolean enabled) {}
    public void triggerNativeCrash() {}
    public void writeDebugMessage(String message) { Log.d(TAG, message); }
    public int connectSSHAgent() { return -1; }
}
