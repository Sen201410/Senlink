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
 * Native node latency: batch of nodes -> one temporary sing-box core
 * (no TUN, one mixed inbound per node routed to that node's outbound),
 * then plain-HTTP GET of the test URL through each inbound, timed from
 * dial (incl. node connect + protocol handshake) to the 204 response.
 * Two attempts share the caller's timeout budget, smaller value wins.
 * Failures never report elapsed time as latency.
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
                // Parallel batch workers: a serial queue made later waves
                // wait out earlier batches and blow the UI's per-request
                // timeout (timeoutMs+2s) before measurement even started.
                for (int i = 0; i < 3; i++) {
                    Thread t = new Thread(SenLinkLatency::workerLoop,
                            "senlink-latency-" + i);
                    t.setDaemon(true);
                    t.start();
                }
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
        int port;
        volatile Long bestMs;
        volatile Long tcpMs;
        volatile boolean done;
        volatile boolean tcpDone;
        volatile boolean replied;
        volatile String error;
        long deadlineAt;
    }

    private static void runBatch(List<Req> batch) {
        List<Entry> entries = new ArrayList<>();
        for (Req r : batch) {
            try {
                JSONObject o = new JSONObject(r.reqJson);
                JSONObject outbound = o.optJSONObject("outbound");
                String testUrl = o.optString("testUrl", "http://www.gstatic.com/generate_204");
                URL u = new URL(testUrl);
                if (!"http".equals(u.getProtocol()) || u.getHost().isEmpty()
                        || outbound == null || outbound.optString("type").isEmpty()
                        || outbound.optString("server").isEmpty()
                        || outbound.optInt("server_port", 0) <= 0) {
                    throw new IllegalArgumentException("bad request");
                }
                Entry e = new Entry();
                e.req = r;
                e.outbound = outbound;
                e.testUrl = testUrl;
                long t = o.optLong("timeoutMs", 3500);
                e.timeoutMs = Math.max(500, Math.min(10000, t));
                entries.add(e);
            } catch (Exception ex) {
                reply(r, false, 0, "unsupported");
            }
        }
        if (entries.isEmpty()) return;
        // Direct TCP handshake probes run in parallel with the via-node
        // measurement (same timeout budget; the UI only waits
        // timeoutMs+2s). Via-node result wins when it succeeds;
        // TCP handshake is the fallback so a broken test URL or
        // temporary core does not blank every node. UDP-only nodes
        // (hy2/tuic) may have no TCP listener -- for those only
        // the via-node path can succeed.
        long batchStart = System.currentTimeMillis();
        for (Entry e : entries) e.deadlineAt = batchStart + e.timeoutMs;
        ExecutorService tcpPool = Executors.newFixedThreadPool(
                Math.min(entries.size(), MAX_BATCH));
        for (Entry e : entries) tcpPool.execute(() -> measureTcp(e));
        tcpPool.shutdown();
        // Via-node measurement in its own thread: core start can block
        // (DNS/interface), and a blocked core must not hold replies --
        // that was the all-timeout bug: TCP results sat ready while the
        // reply waited for the via-node path past the UI's budget.
        Thread via = new Thread(() -> measureEntries(entries), "senlink-latency-via");
        via.setDaemon(true);
        via.start();
        // Hard deadline per entry. Reply as soon as the via-node result
        // lands; if only TCP landed, give via-node a short grace, then
        // reply TCP instead of holding it hostage until timeout.
        while (true) {
            boolean allReplied = true;
            long now = System.currentTimeMillis();
            for (Entry e : entries) {
                if (e.replied) continue;
                boolean graceOver = now - batchStart > 1600;
                if (e.bestMs != null && e.done) {
                    replyEntry(e, e.bestMs);
                } else if (e.done && e.tcpDone) {
                    replyEntry(e, e.bestMs != null ? e.bestMs : e.tcpMs);
                } else if (e.tcpMs != null && graceOver) {
                    replyEntry(e, e.tcpMs);
                } else if (now >= e.deadlineAt) {
                    replyEntry(e, e.bestMs != null ? e.bestMs : e.tcpMs);
                } else {
                    allReplied = false;
                }
            }
            if (allReplied) break;
            try { Thread.sleep(40); } catch (InterruptedException ie) { break; }
        }
        tcpPool.shutdownNow();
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
            waitInbounds(entries);

            ExecutorService pool = Executors.newFixedThreadPool(
                    Math.min(entries.size(), MAX_BATCH));
            for (Entry e : entries) pool.execute(() -> measure(e));
            pool.shutdown();
            long maxTimeout = 0;
            for (Entry e : entries) maxTimeout = Math.max(maxTimeout, e.timeoutMs);
            pool.awaitTermination(maxTimeout + 500, TimeUnit.MILLISECONDS);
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

    /** Inbounds may lag core start; probe (untimed) until they accept. */
    private static void waitInbounds(List<Entry> entries) {
        long deadline = System.currentTimeMillis() + 800;
        for (Entry e : entries) {
            while (System.currentTimeMillis() < deadline) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", e.port), 200);
                    break;
                } catch (Exception ex) {
                    try { Thread.sleep(30); } catch (InterruptedException ie) { return; }
                }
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
        JSONArray inbounds = new JSONArray();
        JSONArray outbounds = new JSONArray();
        JSONArray rules = new JSONArray();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            e.port = freePort();
            inbounds.put(new JSONObject()
                    .put("type", "mixed")
                    .put("tag", "in-" + i)
                    .put("listen", "127.0.0.1")
                    .put("listen_port", e.port));
            JSONObject out = new JSONObject(e.outbound.toString());
            out.put("tag", "node-" + i);
            out.remove("multiplex");
            outbounds.put(out);
            rules.put(new JSONObject()
                    .put("inbound", new JSONArray().put("in-" + i))
                    .put("outbound", "node-" + i));
        }
        outbounds.put(new JSONObject().put("type", "direct").put("tag", "direct"));
        JSONObject config = new JSONObject()
                .put("log", new JSONObject().put("level", "error").put("timestamp", true))
                .put("dns", new JSONObject()
                        .put("servers", new JSONArray().put(new JSONObject()
                                .put("type", "local").put("tag", "local")))
                        .put("final", "local")
                        .put("strategy", "ipv4_only"))
                .put("inbounds", inbounds)
                .put("outbounds", outbounds)
                .put("route", new JSONObject()
                        .put("rules", rules)
                        .put("final", "direct")
                        .put("auto_detect_interface", true)
                        .put("default_domain_resolver",
                                new JSONObject().put("server", "local")));
        return config.toString();
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress("127.0.0.1", 0));
            return s.getLocalPort();
        }
    }

    private static void measure(Entry e) {
        long deadline = e.deadlineAt > 0 ? e.deadlineAt
                : System.currentTimeMillis() + e.timeoutMs;
        for (int attempt = 0; attempt < 2; attempt++) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining < 200) break;
            long t0 = System.nanoTime();
            try {
                int status = httpGetViaProxy(e.port, e.testUrl, (int) remaining);
                long elapsed = Math.max(1,
                        Math.round((System.nanoTime() - t0) / 1_000_000.0));
                if (status == 204 && (e.bestMs == null || elapsed < e.bestMs)) {
                    e.bestMs = elapsed;
                }
            } catch (Exception ignored) {
                // failure: never turn elapsed time into a latency value
            }
        }
        e.done = true;
    }

    /**
     * Direct TCP handshake timing to the node server (tcping style).
     * DNS is resolved first (untimed) through the underlying network so
     * the probe bypasses the TUN; the socket is bound to that network
     * and protected. Two attempts share the budget, smaller wins.
     */
    private static void measureTcp(Entry e) {
        try {
            String host = e.outbound.optString("server");
            int port = e.outbound.optInt("server_port", 0);
            if (host.isEmpty() || port <= 0) return;
            Network network = underlyingNetwork();
            InetAddress[] addrs = network != null
                    ? network.getAllByName(host)
                    : InetAddress.getAllByName(host);
            InetAddress addr = null;
            for (InetAddress a : addrs) {
                if (!(a instanceof Inet6Address)) { addr = a; break; }
            }
            if (addr == null && addrs.length > 0) addr = addrs[0];
            if (addr == null) return;
            long deadline = e.deadlineAt > 0 ? e.deadlineAt
                    : System.currentTimeMillis() + e.timeoutMs;
            for (int attempt = 0; attempt < 2; attempt++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining < 200) break;
                long t0 = System.nanoTime();
                try (Socket socket = new Socket()) {
                    if (network != null) {
                        try { network.bindSocket(socket); } catch (Exception ignored) {}
                    }
                    SenLinkVpnService.protectSocket(socket);
                    socket.connect(new InetSocketAddress(addr, port), (int) remaining);
                    long elapsed = Math.max(1,
                            Math.round((System.nanoTime() - t0) / 1_000_000.0));
                    if (e.tcpMs == null || elapsed < e.tcpMs) e.tcpMs = elapsed;
                } catch (Exception ignored) {
                    // refused/timeout: no fake number
                }
            }
        } catch (Exception ignored) {
        } finally {
            e.tcpDone = true;
        }
    }

    private static Network underlyingNetwork() {
        Network tracked = SenLinkVpnService.currentDefaultNetwork();
        if (tracked != null) return tracked;
        try {
            ConnectivityManager cm =
                    appContext.getSystemService(ConnectivityManager.class);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null
                        && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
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
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Raw socket HTTP through the mixed inbound; avoids cleartext policy. */
    private static int httpGetViaProxy(int proxyPort, String testUrl, int timeoutMs)
            throws Exception {
        URL u = new URL(testUrl);
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : 80;
        String hostHeader = port == 80 ? host : host + ":" + port;
        String request = "GET " + testUrl + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "User-Agent: SenLink/1.1\r\n"
                + "Connection: close\r\n\r\n";
        long deadline = System.currentTimeMillis() + timeoutMs;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", proxyPort),
                    Math.max(1, timeoutMs));
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            StringBuilder head = new StringBuilder();
            int matched = 0;
            while (head.length() < 8192) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) throw new java.io.IOException("timeout");
                socket.setSoTimeout((int) Math.max(1, remain));
                int b = in.read();
                if (b < 0) break;
                head.append((char) b);
                // stop at end of response headers
                if ((matched == 0 || matched == 2) && b == '\r') matched++;
                else if ((matched == 1 || matched == 3) && b == '\n') {
                    matched++;
                    if (matched == 4) break;
                } else matched = 0;
            }
            String first = head.toString().split("\r\n", 2)[0];
            String[] parts = first.split(" ");
            if (parts.length < 2) throw new java.io.IOException("bad response");
            return Integer.parseInt(parts[1]);
        }
    }

    private static void replyEntry(Entry e, Long ms) {
        if (e.replied) return;
        e.replied = true;
        if (ms != null) reply(e.req, true, ms, null);
        else reply(e.req, false, 0, e.error != null ? e.error : "timeout");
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
