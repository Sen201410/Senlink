package com.senlink.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.CancellationSignal;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.ExchangeContext;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.SystemProxyStatus;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

/**
 * Native node latency, FlClash/mihomo style: the core itself measures.
 * FlClash hands its resident mihomo core {proxy, url, timeout} and the
 * core dials through that proxy and HEADs https://www.gstatic.com/
 * generate_204 (default test URL, 5s timeout, up to 32 at once).
 * sing-box exposes the same thing via clash_api:
 *   GET /proxies/{tag}/delay?url=...&timeout=...
 * so a batch of nodes goes into one temporary core (no TUN, no inbound)
 * as plain outbounds and each node is measured by that endpoint.
 * HTTPS on purpose: mihomo warns HTTP test URLs get hijacked by some
 * providers and break on repeated requests. Failures never report
 * elapsed time as latency.
 *
 * The temporary CommandServer is never start()ed: Start() would steal
 * the main VPN core's command.sock. startOrReloadService alone is enough.
 * Request JSON carries node credentials; nothing here logs it.
 */
final class SenLinkLatency {
    private static final String TAG = "SenLinkLatency";
    private static final int MAX_BATCH = 16;
    private static final long COLLECT_MS = 180;

    interface Callback { void onResult(String callbackId, String json); }

    private static final class Req {
        final String reqJson;
        final String callbackId;
        final Callback callback;
        Req(String reqJson, String callbackId, Callback callback) {
            this.reqJson = reqJson;
            this.callbackId = callbackId;
            this.callback = callback;
        }
    }

    private static final LinkedBlockingQueue<Req> QUEUE = new LinkedBlockingQueue<>();
    private static volatile Context appContext;
    private static volatile boolean workerStarted = false;

    static void submit(Context context, String reqJson, String callbackId, Callback callback) {
        appContext = context.getApplicationContext();
        QUEUE.offer(new Req(reqJson, callbackId, callback));
        synchronized (SenLinkLatency.class) {
            if (!workerStarted) {
                workerStarted = true;
                new Thread(SenLinkLatency::workerLoop, "senlink-latency").start();
            }
        }
    }

    private static void workerLoop() {
        while (true) {
            try {
                List<Req> batch = new ArrayList<>();
                batch.add(QUEUE.take());
                // UI fires ~10 concurrent requests; collect the wave so one
                // temporary core measures them all in parallel.
                long deadline = System.currentTimeMillis() + COLLECT_MS;
                while (batch.size() < MAX_BATCH) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) break;
                    Req r = QUEUE.poll(wait, TimeUnit.MILLISECONDS);
                    if (r == null) break;
                    batch.add(r);
                }
                runBatch(batch);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.w(TAG, "worker", t);
            }
        }
    }

    private static final class Entry {
        Req req;
        JSONObject outbound;
        String testUrl;
        long timeoutMs;
        String tag;
        int apiPort;
        String apiSecret;
        volatile Long bestMs;
        volatile boolean done;
        volatile String error;
    }

    private static void runBatch(List<Req> batch) {
        List<Entry> entries = new ArrayList<>();
        for (Req r : batch) {
            try {
                JSONObject o = new JSONObject(r.reqJson);
                JSONObject outbound = o.optJSONObject("outbound");
                String testUrl = o.optString("testUrl", "https://www.gstatic.com/generate_204");
                URL u = new URL(testUrl);
                if (!("https".equals(u.getProtocol()) || "http".equals(u.getProtocol()))
                        || u.getHost().isEmpty()
                        || outbound == null || outbound.optString("type").isEmpty()
                        || outbound.optString("server").isEmpty()
                        || outbound.optInt("server_port", 0) <= 0) {
                    throw new IllegalArgumentException("bad request");
                }
                Entry e = new Entry();
                e.req = r;
                e.outbound = outbound;
                e.testUrl = testUrl;
                long t = o.optLong("timeoutMs", 5000);
                e.timeoutMs = Math.max(500, Math.min(10000, t));
                entries.add(e);
            } catch (Exception ex) {
                reply(r, false, 0, "unsupported");
            }
        }
        if (entries.isEmpty()) return;
        measureEntries(entries);
        for (Entry e : entries) {
            if (e.bestMs != null) reply(e.req, true, e.bestMs, null);
            else reply(e.req, false, 0, e.error != null ? e.error : "timeout");
        }
    }

    /**
     * One temporary core for the whole list. If the core refuses to start
     * (one node's outbound is invalid), bisect so a single bad node cannot
     * fail the other nine in the wave.
     */
    private static void measureEntries(List<Entry> entries) {
        CommandServer server = null;
        try {
            String config = buildConfig(entries);
            SenLinkVpnService.ensureLibboxSetup(appContext);
            server = Libbox.newCommandServer(new Handler(), new Platform(appContext));
            // No server.start(): that listens on command.sock and would
            // steal it from the running VPN core.
            server.startOrReloadService(config, new OverrideOptions());
            waitApi(entries.get(0).apiPort);

            ExecutorService pool = Executors.newFixedThreadPool(
                    Math.min(entries.size(), MAX_BATCH));
            for (Entry e : entries) pool.execute(() -> measure(e));
            pool.shutdown();
            long maxTimeout = 0;
            for (Entry e : entries) maxTimeout = Math.max(maxTimeout, e.timeoutMs);
            pool.awaitTermination(maxTimeout + 3000, TimeUnit.MILLISECONDS);
            pool.shutdownNow();
        } catch (Throwable t) {
            Log.w(TAG, "batch failed: " + t.getClass().getSimpleName());
            if (entries.size() > 1) {
                int mid = entries.size() / 2;
                measureEntries(new ArrayList<>(entries.subList(0, mid)));
                measureEntries(new ArrayList<>(entries.subList(mid, entries.size())));
            } else {
                entries.get(0).error = "unsupported";
                logToUi("延迟测速启动失败: " + safeMessage(t));
            }
        } finally {
            if (server != null) {
                try { server.closeService(); } catch (Throwable ignored) {}
                try { server.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Clash API listener may lag core start; probe until it accepts. */
    private static void waitApi(int apiPort) {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", apiPort), 200);
                return;
            } catch (Exception ex) {
                try { Thread.sleep(30); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private static String safeMessage(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        // Never surface config/credentials; kernel errors name the field only.
        return m.length() > 200 ? m.substring(0, 200) : m;
    }

    private static void logToUi(String message) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "log");
            ev.put("message", message);
            ev.put("level", "warn");
            MainActivity.sendNativeEvent(ev.toString());
        } catch (Exception ignored) {}
    }

    private static String buildConfig(List<Entry> entries) throws Exception {
        JSONArray outbounds = new JSONArray();
        int apiPort = freePort();
        String secret = java.util.UUID.randomUUID().toString();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            e.tag = "node-" + i;
            e.apiPort = apiPort;
            e.apiSecret = secret;
            JSONObject out = new JSONObject(e.outbound.toString());
            out.put("tag", e.tag);
            out.remove("multiplex");
            outbounds.put(out);
        }
        outbounds.put(new JSONObject().put("type", "direct").put("tag", "direct"));
        JSONObject config = new JSONObject()
                .put("log", new JSONObject().put("level", "error").put("timestamp", true))
                .put("dns", new JSONObject()
                        .put("servers", new JSONArray().put(new JSONObject()
                                .put("type", "local").put("tag", "local")))
                        .put("final", "local")
                        .put("strategy", "ipv4_only"))
                .put("outbounds", outbounds)
                .put("route", new JSONObject()
                        .put("final", "direct")
                        .put("auto_detect_interface", true)
                        .put("default_domain_resolver",
                                new JSONObject().put("server", "local")))
                .put("experimental", new JSONObject()
                        .put("clash_api", new JSONObject()
                                .put("external_controller", "127.0.0.1:" + apiPort)
                                .put("secret", secret)));
        return config.toString();
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress("127.0.0.1", 0));
            return s.getLocalPort();
        }
    }

    private static void measure(Entry e) {
        try {
            long delay = clashDelay(e);
            if (delay > 0) e.bestMs = delay;
        } catch (Exception ignored) {
            // failure: never turn elapsed time into a latency value
        }
        e.done = true;
    }

    /**
     * Clash API delay test, same call FlClash makes into mihomo:
     * core dials through the named outbound and HEADs the test URL.
     * Returns {"delay": ms} on success, 503 on failure.
     */
    private static long clashDelay(Entry e) throws Exception {
        String path = "/proxies/" + e.tag + "/delay?url="
                + java.net.URLEncoder.encode(e.testUrl, "UTF-8")
                + "&timeout=" + e.timeoutMs;
        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + e.apiPort + "\r\n"
                + "Authorization: Bearer " + e.apiSecret + "\r\n"
                + "Connection: close\r\n\r\n";
        int socketTimeout = (int) e.timeoutMs + 2000;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", e.apiPort), 2000);
            socket.setSoTimeout(socketTimeout);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            StringBuilder resp = new StringBuilder();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && resp.length() < 16384) {
                resp.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            String body = resp.toString();
            int split = body.indexOf("\r\n\r\n");
            if (split < 0) throw new java.io.IOException("bad response");
            String head = body.substring(0, split);
            if (!head.startsWith("HTTP/1.1 200") && !head.startsWith("HTTP/1.0 200")) {
                throw new java.io.IOException("delay test failed");
            }
            JSONObject o = new JSONObject(body.substring(split + 4).trim());
            long delay = o.optLong("delay", 0);
            if (delay <= 0) throw new java.io.IOException("no delay");
            return delay;
        }
    }

    private static void reply(Req r, boolean ok, long latency, String error) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            if (ok) o.put("latency", latency);
            else o.put("error", error != null ? error : "timeout");
            r.callback.onResult(r.callbackId, o.toString());
        } catch (Exception ignored) {}
    }

    // ---------- command server handler (no-op) ----------

    private static final class Handler implements CommandServerHandler {
        public void serviceStop() {}
        public void serviceReload() {}
        public SystemProxyStatus getSystemProxyStatus() {
            SystemProxyStatus s = new SystemProxyStatus();
            s.setAvailable(false);
            s.setEnabled(false);
            return s;
        }
        public void setSystemProxyEnabled(boolean enabled) {}
        public void triggerNativeCrash() {}
        public void writeDebugMessage(String message) {}
        public int connectSSHAgent() { return -1; }
    }

    // ---------- platform interface for the temporary core ----------

    private static final class Platform implements PlatformInterface {
        private final Context ctx;
        private volatile InterfaceUpdateListener listener;

        Platform(Context ctx) { this.ctx = ctx; }

        public boolean usePlatformAutoDetectInterfaceControl() { return true; }

        public void autoDetectInterfaceControl(int fd) {
            // Bypass the TUN when the VPN is up, so node dials go direct.
            SenLinkVpnService.protectFd(fd);
        }

        public int openTun(TunOptions options) throws Exception {
            throw new Exception("no tun in latency core");
        }

        private Network defaultNetwork() {
            // The main VPN core tracks the real underlying network via a
            // NOT_VPN callback; reuse it. Picking the first NOT_VPN network
            // from getAllNetworks() can land on cellular while Wi-Fi is the
            // actual default (both radios up), and then interface binding +
            // local DNS go out the wrong radio and every node times out.
            Network tracked = SenLinkVpnService.currentDefaultNetwork();
            if (tracked != null) return tracked;
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return active;
                }
            }
            Network best = null;
            int bestScore = -1;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    continue;
                }
                int score = 0;
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 3;
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score += 2;
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 1;
                if (score > bestScore) { bestScore = score; best = n; }
            }
            return best;
        }

        public void startDefaultInterfaceMonitor(InterfaceUpdateListener l) {
            listener = l;
            notifyListener();
        }

        public void closeDefaultInterfaceMonitor(InterfaceUpdateListener l) {
            if (listener == l) listener = null;
        }

        private void notifyListener() {
            InterfaceUpdateListener l = listener;
            if (l == null) return;
            Network network = defaultNetwork();
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            LinkProperties lp = (cm != null && network != null)
                    ? cm.getLinkProperties(network) : null;
            String name = lp != null ? lp.getInterfaceName() : null;
            if (name == null) {
                l.updateDefaultInterface("", -1, false, false);
                return;
            }
            int index = -1;
            try {
                NetworkInterface ni = NetworkInterface.getByName(name);
                if (ni != null) index = ni.getIndex();
            } catch (Exception ignored) {}
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            boolean expensive = caps != null
                    && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            l.updateDefaultInterface(name, index, expensive, false);
        }

        public NetworkInterfaceIterator getInterfaces() throws Exception {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            List<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
            if (cm != null) {
                List<NetworkInterface> javaIfaces =
                        Collections.list(NetworkInterface.getNetworkInterfaces());
                for (Network network : cm.getAllNetworks()) {
                    LinkProperties lp = cm.getLinkProperties(network);
                    NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    if (lp == null || caps == null || lp.getInterfaceName() == null) continue;
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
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
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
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
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        type = Libbox.InterfaceTypeWIFI;
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        type = Libbox.InterfaceTypeCellular;
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        type = Libbox.InterfaceTypeEthernet;
                    }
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
                    iface.setMetered(!caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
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

        private StringIterator stringIterator(final List<String> items) {
            return new StringIterator() {
                private int i = 0;
                public boolean hasNext() { return i < items.size(); }
                public int len() { return items.size(); }
                public String next() { return items.get(i++); }
            };
        }

        public ConnectionOwner findConnectionOwner(int ipProtocol, String sourceAddress,
                int sourcePort, String destinationAddress, int destinationPort)
                throws Exception {
            throw new Exception("not supported");
        }

        public LocalDNSTransport localDNSTransport() {
            return new LocalDNSTransport() {
                public boolean raw() { return Build.VERSION.SDK_INT >= 29; }

                public void exchange(final ExchangeContext c, byte[] message)
                        throws Exception {
                    Network network = defaultNetwork();
                    if (network == null || Build.VERSION.SDK_INT < 29) {
                        throw new Exception("missing default interface");
                    }
                    final CountDownLatch latch = new CountDownLatch(1);
                    DnsResolver.getInstance().rawQuery(network, message,
                        DnsResolver.FLAG_NO_RETRY, Runnable::run, new CancellationSignal(),
                        new DnsResolver.Callback<byte[]>() {
                            public void onAnswer(byte[] answer, int rcode) {
                                if (rcode == 0) c.rawSuccess(answer);
                                else c.errorCode(rcode);
                                latch.countDown();
                            }
                            public void onError(DnsResolver.DnsException error) {
                                c.errorCode(2);
                                latch.countDown();
                            }
                        });
                    if (!latch.await(5, TimeUnit.SECONDS)) c.errorCode(2);
                }

                public void lookup(final ExchangeContext c, String networkName,
                        String domain) throws Exception {
                    Network network = defaultNetwork();
                    if (network == null) throw new Exception("missing default interface");
                    if (Build.VERSION.SDK_INT >= 29) {
                        int type = networkName.endsWith("4") ? DnsResolver.TYPE_A
                            : networkName.endsWith("6") ? DnsResolver.TYPE_AAAA : 0;
                        final CountDownLatch latch = new CountDownLatch(1);
                        DnsResolver.Callback<Collection<InetAddress>> callback =
                            new DnsResolver.Callback<Collection<InetAddress>>() {
                                public void onAnswer(Collection<InetAddress> answer,
                                        int rcode) {
                                    if (rcode == 0) {
                                        StringBuilder sb = new StringBuilder();
                                        for (InetAddress a : answer) {
                                            if (a.getHostAddress() != null) {
                                                if (sb.length() > 0) sb.append("\n");
                                                sb.append(a.getHostAddress());
                                            }
                                        }
                                        c.success(sb.toString());
                                    } else {
                                        c.errorCode(rcode);
                                    }
                                    latch.countDown();
                                }
                                public void onError(DnsResolver.DnsException error) {
                                    c.errorCode(2);
                                    latch.countDown();
                                }
                            };
                        if (type != 0) {
                            DnsResolver.getInstance().query(network, domain, type,
                                DnsResolver.FLAG_NO_RETRY, Runnable::run,
                                new CancellationSignal(), callback);
                        } else {
                            DnsResolver.getInstance().query(network, domain,
                                DnsResolver.FLAG_NO_RETRY, Runnable::run,
                                new CancellationSignal(), callback);
                        }
                        if (!latch.await(5, TimeUnit.SECONDS)) c.errorCode(2);
                    } else {
                        InetAddress[] all = network.getAllByName(domain);
                        StringBuilder sb = new StringBuilder();
                        for (InetAddress a : all) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(a.getHostAddress());
                        }
                        c.success(sb.toString());
                    }
                }
            };
        }

        public boolean underNetworkExtension() { return false; }
        public boolean underAppStore() { return false; }
        public boolean includeAllNetworks() { return false; }
        public void clearDNSCache() {}
        public WIFIState readWIFIState() { return new WIFIState("", ""); }
        public void sendNotification(io.nekohasekai.libbox.Notification n) {}
        public void cancelNotification(String identifier, int typeID) {}
        public void startNeighborMonitor(NeighborUpdateListener l) {}
        public void closeNeighborMonitor(NeighborUpdateListener l) {}
        public void registerMyInterface(String name) {}
        public boolean usePlatformShell() { return false; }
        public void checkPlatformShell() throws Exception {
            throw new Exception("not supported");
        }
        public ShellSession openShellSession(PlatformUser user, String command,
                StringIterator environ, String term, int rows, int cols) throws Exception {
            throw new Exception("not supported");
        }
        public PlatformUser lookupUser(String username) throws Exception {
            throw new Exception("not supported");
        }
        public String lookupSFTPServer() throws Exception {
            throw new Exception("not supported");
        }
        public String readSystemSSHHostKey() throws Exception {
            throw new Exception("not supported");
        }
        public String tailscaleHostname() { return ""; }
        public boolean usePlatformBridge() { return false; }
        public BridgeSession createBridge(BridgeOptions options) throws Exception {
            throw new Exception("not supported");
        }
    }
}
