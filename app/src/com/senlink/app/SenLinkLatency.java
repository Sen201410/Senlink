package com.senlink.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import org.json.JSONObject;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Node latency, simplest reliable caliber: direct TCP handshake timing
 * to the node server (tcping style), the same number other clients
 * show. No temporary core, no request through the node -- that path
 * kept timing out on device. DNS is resolved first (untimed) through
 * the underlying network so the probe bypasses the TUN; the socket is
 * bound to that network and protected. Two attempts share the
 * caller's timeout budget, smaller value wins. Failures never report
 * elapsed time as latency. UDP-only nodes (hy2/tuic) may have no TCP
 * listener and will honestly show timeout.
 * Request JSON carries node credentials; nothing here logs it.
 */
final class SenLinkLatency {
    private static final String TAG = "SenLinkLatency";

    interface Callback { void onResult(String callbackId, String json); }

    private static final ExecutorService POOL = Executors.newFixedThreadPool(16);
    private static volatile Context appContext;

    static void submit(Context context, String reqJson, String callbackId,
                       Callback callback) {
        appContext = context.getApplicationContext();
        POOL.execute(() -> run(reqJson, callbackId, callback));
    }

    private static void run(String reqJson, String callbackId, Callback callback) {
        AtomicBoolean replied = new AtomicBoolean(false);
        try {
            JSONObject o = new JSONObject(reqJson);
            String host = "";
            int port = 0;
            JSONObject outbound = o.optJSONObject("outbound");
            if (outbound != null) {
                host = outbound.optString("server");
                port = outbound.optInt("server_port", 0);
            }
            if (host.isEmpty() || port <= 0) {
                // Fallback: raw node fields, in case outbound conversion
                // dropped something. TCP timing needs only host:port.
                JSONObject node = o.optJSONObject("node");
                if (node != null) {
                    host = node.optString("host");
                    port = node.optInt("port", 0);
                }
            }
            if (host.isEmpty() || port <= 0 || "0.0.0.0".equals(host)) {
                reply(replied, callback, callbackId, false, 0, "unsupported");
                return;
            }
            long t = o.optLong("timeoutMs", 3500);
            long timeoutMs = Math.max(500, Math.min(10000, t));
            long deadline = System.currentTimeMillis() + timeoutMs;
            // Watchdog: DNS can hang past the budget; reply timeout at
            // the deadline instead of leaving the UI hanging.
            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(timeoutMs + 200);
                } catch (InterruptedException ignored) {
                    return;
                }
                reply(replied, callback, callbackId, false, 0, "timeout");
            }, "senlink-latency-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            Network network = underlyingNetwork();
            InetAddress addr = resolve(host, network);
            if (addr == null) {
                reply(replied, callback, callbackId, false, 0, "timeout");
                return;
            }
            Long best = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining < 200) break;
                long t0 = System.nanoTime();
                try (Socket socket = new Socket()) {
                    if (network != null) {
                        try { network.bindSocket(socket); }
                        catch (Exception ignored) {}
                    }
                    SenLinkVpnService.protectSocket(socket);
                    socket.connect(new InetSocketAddress(addr, port),
                            (int) remaining);
                    long elapsed = Math.max(1, Math.round(
                            (System.nanoTime() - t0) / 1_000_000.0));
                    if (best == null || elapsed < best) best = elapsed;
                } catch (Exception ignored) {
                    // refused/timeout: no fake number
                }
            }
            if (best != null) {
                reply(replied, callback, callbackId, true, best, null);
            } else {
                reply(replied, callback, callbackId, false, 0, "timeout");
            }
        } catch (Exception e) {
            Log.w(TAG, "measure failed: " + e.getClass().getSimpleName());
            reply(replied, callback, callbackId, false, 0, "unsupported");
        }
    }

    private static InetAddress resolve(String host, Network network) {
        InetAddress[] addrs = null;
        if (network != null) {
            try {
                addrs = network.getAllByName(host);
            } catch (Exception ignored) {
                addrs = null;
            }
        }
        if (addrs == null || addrs.length == 0) {
            try {
                addrs = InetAddress.getAllByName(host);
            } catch (Exception ignored) {
                return null;
            }
        }
        for (InetAddress a : addrs) {
            if (!(a instanceof Inet6Address)) return a;
        }
        return addrs.length > 0 ? addrs[0] : null;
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
                        || !caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        || !caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    continue;
                }
                int score = 0;
                if (caps.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 3;
                else if (caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_ETHERNET)) score += 2;
                else if (caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR)) score += 1;
                if (score > bestScore) { bestScore = score; best = n; }
            }
            return best;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void reply(AtomicBoolean replied, Callback callback,
                              String callbackId, boolean ok, long latency,
                              String error) {
        if (!replied.compareAndSet(false, true)) return;
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            if (ok) o.put("latency", latency);
            else o.put("error", error != null ? error : "timeout");
            callback.onResult(callbackId, o.toString());
        } catch (Exception ignored) {}
    }
}
