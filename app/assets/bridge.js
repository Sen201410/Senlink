// SenLink native bridge: builds sing-box config from UI state, receives native events.
// Injected into index.html at packaging time (see build.sh / progress.md).
(function () {
  "use strict";

  // Storage guard: mirror senlink-v3 to native SharedPreferences so a
  // WebView origin change / storage wipe can never lose subscriptions.
  // Empty-subs writes never overwrite a non-empty native backup;
  // explicit clear-all (removeItem) clears the backup too.
  (function () {
    try {
      var KEY = "senlink-v3";
      function subsOf(raw) {
        try { var o = JSON.parse(raw || "null"); return o && Array.isArray(o.subs) ? o.subs.length : 0; }
        catch (e) { return 0; }
      }
      var native = window.SenLinkNative;
      if (!native || !native.loadState) return;
      var local = null;
      try { local = localStorage.getItem(KEY); } catch (e) {}
      var backup = null;
      try { backup = native.loadState(); } catch (e) {}
      if (subsOf(local) === 0 && subsOf(backup) > 0) {
        try { localStorage.setItem(KEY, backup); } catch (e) {}
      } else if (subsOf(local) > 0 && subsOf(backup) === 0) {
        try { native.saveState(local); } catch (e) {}
      }
      var origSet = localStorage.setItem.bind(localStorage);
      localStorage.setItem = function (k, v) {
        origSet(k, v);
        if (k === KEY && subsOf(v) > 0) { try { native.saveState(v); } catch (e) {} }
      };
      var origRemove = localStorage.removeItem.bind(localStorage);
      localStorage.removeItem = function (k) {
        origRemove(k);
        if (k === KEY && native.clearState) { try { native.clearState(); } catch (e) {} }
      };
    } catch (e) {}
  })();


  function tlsOf(node, extra) {
    var tls = { enabled: true, server_name: extra.sni || node.host };
    if (extra.fp) tls.utls = { enabled: true, fingerprint: extra.fp };
    if (extra.security === "reality" || extra.pbk) {
      tls.reality = { enabled: true, public_key: extra.pbk || "", short_id: extra.sid || "" };
      if (!tls.utls) tls.utls = { enabled: true, fingerprint: "chrome" };
    }
    if (extra.insecure === "1" || extra.insecure === "true" || extra.insecure === true) tls.insecure = true;
    if (extra.alpn) tls.alpn = String(extra.alpn).split(",").map(function (s) { return s.trim(); }).filter(Boolean);
    return tls;
  }

  function transportOf(extra) {
    var net = (extra.network || "tcp").toLowerCase();
    if (net === "ws") {
      var t = { type: "ws", path: extra.path || "/" };
      var host = extra.hostHeader || extra.sni;
      if (host) t.headers = { Host: host };
      return t;
    }
    if (net === "grpc") return { type: "grpc", service_name: extra.path || extra.serviceName || "" };
    if (net === "http" || net === "h2") return { type: "http", path: extra.path || "/" };
    if (net === "httpupgrade") return { type: "httpupgrade", path: extra.path || "/" };
    return null;
  }

  // Node {name,proto,host,port,raw,extra} -> sing-box outbound. Throws on unsupported.
  window.__senlinkOutbound = function (node) {
    var e = node.extra || {};
    var proto = String(node.proto || "").toLowerCase();
    var base = { tag: "proxy", server: node.host, server_port: node.port };
    var out;
    switch (proto) {
      case "vmess":
        out = Object.assign({ type: "vmess" }, base, {
          uuid: e.uuid || "",
          security: e.cipher || "auto",
          alter_id: parseInt(e.alterId || "0", 10) || 0
        });
        if (e.tls === "tls" || e.security === "tls") out.tls = tlsOf(node, e);
        break;
      case "vless":
        out = Object.assign({ type: "vless" }, base, { uuid: e.uuid || "" });
        if (e.flow) out.flow = e.flow;
        if (e.security === "tls" || e.security === "reality" || e.tls || e.pbk) out.tls = tlsOf(node, e);
        break;
      case "trojan":
        out = Object.assign({ type: "trojan" }, base, { password: e.password || "", tls: tlsOf(node, e) });
        break;
      case "ss":
      case "shadowsocks":
        out = Object.assign({ type: "shadowsocks" }, base, {
          method: e.method || "aes-128-gcm",
          password: e.password || ""
        });
        break;
      case "hysteria2":
      case "hy2":
        out = Object.assign({ type: "hysteria2" }, base, { password: e.password || "", tls: tlsOf(node, e) });
        if (e.obfs) out.obfs = { type: e.obfs, password: e.obfsPassword || e.password || "" };
        break;
      case "hysteria":
        out = Object.assign({ type: "hysteria" }, base, {
          auth_str: e.auth || e.password || "",
          up_mbps: parseInt(e.up || "0", 10) || undefined,
          down_mbps: parseInt(e.down || "0", 10) || undefined,
          tls: tlsOf(node, e)
        });
        break;
      case "tuic":
        out = Object.assign({ type: "tuic" }, base, {
          uuid: e.uuid || "",
          password: e.password || "",
          congestion_control: e.congestion || "cubic",
          tls: tlsOf(node, e)
        });
        if (!out.tls.alpn) out.tls.alpn = ["h3"];
        break;
      case "socks":
      case "socks5":
        out = Object.assign({ type: "socks" }, base, { version: "5" });
        if (e.username) { out.username = e.username; out.password = e.password || ""; }
        break;
      case "http":
      case "https":
        out = Object.assign({ type: "http" }, base);
        if (e.username) { out.username = e.username; out.password = e.password || ""; }
        if (proto === "https") out.tls = tlsOf(node, e);
        break;
      default:
        throw new Error("不支持的协议: " + proto);
    }
    var tr = transportOf(e);
    if (tr && ["vmess", "vless", "trojan"].indexOf(proto) >= 0) out.transport = tr;
    return out;
  };


  // Latency: UI calls SenLinkNative.measureLatency({node,...}); convert the
  // node to a sing-box outbound here (single source of truth for protocols)
  // and hand native {timeoutMs,testUrl,outbound}. Unsupported/info nodes
  // fail immediately instead of reporting a fake number.
  (function () {
    var raw = window.SenLinkNative;
    // Do not Proxy-wrap the Java bridge object, and do not gate on
    // typeof === "function": host-object methods are not plain JS
    // functions on every WebView. A plain wrapper with real JS
    // functions also satisfies the UI's typeof check in nativeMethod().
    if (!raw || raw.measureLatency == null) return;
    var wrapped = {};
    ["setTheme", "isSystemLight", "saveState", "loadState", "clearState",
     "getSystemTheme", "startVpn", "stopVpn", "fetchUrl", "saveBase64"
    ].forEach(function (name) {
      if (raw[name] != null) {
        wrapped[name] = function () { return raw[name].apply(raw, arguments); };
      }
    });
    wrapped.measureLatency = function (reqJson, callbackId) {
      try {
        var req = JSON.parse(reqJson);
        req.outbound = window.__senlinkOutbound(req.node || {});
        /* keep node: native TCP timing falls back to host/port */
        raw.measureLatency(JSON.stringify(req), callbackId);
      } catch (e) {
        if (window.__senlinkLatencyResult) {
          window.__senlinkLatencyResult(callbackId,
            JSON.stringify({ ok: false, error: "unsupported" }));
        }
      }
    };
    window.SenLinkNative = wrapped;
  })();

  function applySettings(out, settings) {
    if (settings.tfo) out.tcp_fast_open = true;
    if (settings.udp === false && ["vmess","vless","trojan","shadowsocks"].indexOf(out.type) >= 0) out.network = "tcp";
    if (settings.mux && !out.flow && ["vmess","vless","trojan","shadowsocks"].indexOf(out.type) >= 0)
      out.multiplex = { enabled: true, protocol: "smux", max_connections: 4 };
    return out;
  }

  function accelOutbounds(state, settings, mainOutbound) {
    // lowest/failover -> sing-box urltest over all real nodes of active sub
    if (settings.accel !== "lowest" && settings.accel !== "failover") return null;
    var sub = (state.subs || []).find(function (x) { return x.id === state.activeSubId; }) || (state.subs || [])[0];
    if (!sub || !sub.nodes || sub.nodes.length < 2) return null;
    var outs = [], tags = [];
    sub.nodes.forEach(function (n, i) {
      if (/剩余流量|套餐到期|距离下次|流量重置|到期时间/.test(n.name || "") || !n.host || n.host === "0.0.0.0") return;
      try {
        var o = window.__senlinkOutbound(n);
        o.tag = "node-" + i;
        applySettings(o, settings);
        outs.push(o); tags.push(o.tag);
      } catch (e) {}
    });
    if (tags.length < 2) return null;
    return [{ type: "urltest", tag: "proxy", outbounds: tags,
              url: "http://www.gstatic.com/generate_204", interval: "3m", tolerance: 50 }].concat(outs);
  }

  // UI state -> sing-box config JSON string. mode: rule | global | direct
  window.__senlinkBuildConfig = function (state, node) {
    var settings = state.settings || {};
    var mode = state.mode || "rule";
    if (/剩余流量|套餐到期|距离下次|流量重置|到期时间/.test(node.name || "") || !node.host || node.host === "0.0.0.0")
      throw new Error("选中的是流量信息节点，不是真节点，换一个节点再连");
    var outbound = window.__senlinkOutbound(node);
    applySettings(outbound, settings);
    var finalOut = mode === "direct" ? "direct" : "proxy";

    var rules = [];
    if (settings.sniff !== false) rules.push({ action: "sniff" });
    rules.push(
      { protocol: "dns", action: "hijack-dns" },
      { ip_is_private: true, outbound: "direct" }
    );
    (state.rules || []).forEach(function (r) {
      if (!r || !r.domain) return;
      var target = r.action === "direct" ? "direct" : r.action === "block" ? "block" : "proxy";
      if (target === "block") rules.push({ domain_suffix: [r.domain], action: "reject" });
      else rules.push({ domain_suffix: [r.domain], outbound: target });
    });
    var ruleSets = [];
    if (mode === "rule") {
      ruleSets = [
        { type: "local", tag: "geosite-cn", format: "binary", path: "geosite-cn.srs" },
        { type: "local", tag: "geoip-cn", format: "binary", path: "geoip-cn.srs" }
      ];
      rules.push({ rule_set: ["geosite-cn", "geoip-cn"], outbound: "direct" });
    }

    // Local DNS must NOT be a plain UDP server routed via final=proxy:
    // resolving the proxy node's own hostname then depends on the proxy
    // itself (dead loop once the DNS cache expires -> connected, 0 traffic).
    // type:"local" uses the platform LocalDNSTransport on the real network.
    var localServer = { type: "local", tag: "local" };
    var dnsRemote = settings.dns || "https://dns.google/dns-query";
    var dnsHost = dnsRemote.replace(/^https?:\/\//, "").split("/")[0].split(":")[0];
    // NOTE: detour to the empty "direct" outbound is rejected by sing-box
    // ("detour to an empty direct outbound makes no sense") and kills start.
    var remoteServer = /^\d+\.\d+\.\d+\.\d+$/.test(dnsHost)
      ? { type: "udp", tag: "remote", server: dnsHost }
      : { type: "https", tag: "remote", server: dnsHost, domain_resolver: "local" };
    if (finalOut === "proxy") remoteServer.detour = "proxy";
    var config = {
      log: { level: settings.logLevel || "info", timestamp: true },
      dns: {
        servers: [
          remoteServer,
          localServer
        ],
        rules: mode === "rule" ? [{ rule_set: ["geosite-cn"], server: "local" }] : [],
        final: mode === "direct" ? "local" : "remote",
        strategy: settings.ipv6 ? "prefer_ipv4" : "ipv4_only"
      },
      inbounds: [
        {
          type: "tun", tag: "tun-in",
          address: settings.ipv6 ? ["172.19.0.1/30", "fdfe:dcba:9876::1/126"] : ["172.19.0.1/30"],
          mtu: 9000,
          auto_route: true,
          strict_route: false,
          stack: "gvisor"
        }
      ],
      outbounds: (accelOutbounds(state, settings, outbound) || [outbound]).concat([{ type: "direct", tag: "direct" }]),
      route: {
        rules: rules,
        rule_set: ruleSets,
        final: finalOut,
        auto_detect_interface: true,
        default_domain_resolver: { server: "local" }
      },
      experimental: {
        cache_file: { enabled: true }
      }
    };
    if (settings.perApp && settings.perAppApps) {
      var pkgs = Object.keys(settings.perAppApps).filter(function (k) { return settings.perAppApps[k]; });
      if (pkgs.length) {
        if (settings.perAppMode === "bypass") config.inbounds[0].exclude_package = pkgs;
        else config.inbounds[0].include_package = pkgs;
      }
    }
    if (settings.lan) {
      config.inbounds.push({ type: "mixed", tag: "mixed-in", listen: "0.0.0.0",
                             listen_port: parseInt(settings.lanPort || "2080", 10) || 2080 });
    }
    return JSON.stringify(config);
  };

  // Full error overlay: toast truncates, so show the whole kernel error.
  function showError(msg) {
    try {
      var old = document.getElementById("senlink-error");
      if (old) old.remove();
      var dark = !document.documentElement.classList.contains("light");
      var wrap = document.createElement("div");
      wrap.id = "senlink-error";
      wrap.style.cssText = "position:fixed;inset:0;z-index:10000;background:rgba(0,0,0,.55);" +
        "display:flex;align-items:center;justify-content:center;padding:24px;box-sizing:border-box";
      var card = document.createElement("div");
      card.style.cssText = "max-width:520px;width:100%;border-radius:20px;padding:20px;box-sizing:border-box;" +
        (dark ? "background:#1c1c1e;color:#fff" : "background:#fff;color:#111");
      var title = document.createElement("div");
      title.textContent = "连接失败";
      title.style.cssText = "font-size:17px;font-weight:600;margin-bottom:10px";
      var body = document.createElement("div");
      body.textContent = msg;
      body.style.cssText = "font-size:13px;line-height:1.55;white-space:pre-wrap;word-break:break-all;" +
        "max-height:45vh;overflow:auto;user-select:text;-webkit-user-select:text";
      var hint = document.createElement("div");
      hint.textContent = "完整错误已写入运行日志（设置 → 更多功能 → 运行日志）。";
      hint.style.cssText = "font-size:12px;opacity:.6;margin-top:10px";
      var row = document.createElement("div");
      row.style.cssText = "display:flex;gap:10px;margin-top:16px";
      function btn(label, primary, fn) {
        var b = document.createElement("button");
        b.textContent = label;
        b.style.cssText = "flex:1;border:0;border-radius:12px;padding:12px;font-size:15px;cursor:pointer;" +
          (primary ? "background:#2563eb;color:#fff"
                   : (dark ? "background:#2c2c2e;color:#fff" : "background:#f0f0f2;color:#111"));
        b.onclick = fn;
        return b;
      }
      row.appendChild(btn("复制错误", false, function () {
        try { navigator.clipboard.writeText(msg); } catch (e) {}
        wrap.remove();
      }));
      row.appendChild(btn("知道了", true, function () { wrap.remove(); }));
      card.appendChild(title); card.appendChild(body); card.appendChild(hint); card.appendChild(row);
      wrap.appendChild(card);
      wrap.onclick = function (e) { if (e.target === wrap) wrap.remove(); };
      document.body.appendChild(wrap);
    } catch (e) {}
  }

  // Native -> UI events: {type:"connected"|"disconnected"|"error"|"traffic"|"log", ...}
  window.__senlinkTraffic = null;
  window.__senlinkNativeEvent = function (json) {
    var ev;
    try { ev = typeof json === "string" ? JSON.parse(json) : json; } catch (e) { return; }
    var hook = window.__senlinkHook;
    if (!hook) return;
    if (ev.type === "connected") {
      hook.setConnecting(false);
      hook.setConnected(true);
      hook.setSession({ start: Date.now(), up: 0, down: 0, upRate: 0, downRate: 0, hist: [] });
      hook.toast("已连接");
      hook.log("VPN 已连接", "ok");
    } else if (ev.type === "disconnected") {
      hook.setConnecting(false);
      hook.setConnected(false);
      hook.setSession({ start: 0, up: 0, down: 0, upRate: 0, downRate: 0, hist: [] });
      window.__senlinkTraffic = null;
      if (ev.message) hook.log(ev.message, "warn");
    } else if (ev.type === "error") {
      hook.setConnecting(false);
      hook.setConnected(false);
      var msg = String(ev.message || "未知错误");
      hook.toast("连接失败");
      hook.log("连接失败: " + msg, "warn");
      showError(msg);
    } else if (ev.type === "traffic") {
      window.__senlinkTraffic = { up: ev.up || 0, down: ev.down || 0, upRate: ev.upRate || 0, downRate: ev.downRate || 0 };
    } else if (ev.type === "log") {
      hook.log(ev.message || "", ev.level || "info");
    }
  };
})();

// Theme sync: html.light class -> native status/nav bar colors
(function () {
  function sync() {
    try {
      var light = document.documentElement.classList.contains("light");
      if (window.SenLinkNative && SenLinkNative.setTheme) SenLinkNative.setTheme(light);
    } catch (e) {}
  }
  sync();
  try {
    new MutationObserver(sync).observe(document.documentElement, { attributes: true, attributeFilter: ["class"] });
  } catch (e) {}
  document.addEventListener("DOMContentLoaded", sync);
})();

// Update check: GitHub Releases latest vs bundled version, banner on newer.
(function () {
  var CURRENT = "1.1";
  function newer(a, b) {
    var pa = a.replace(/^v/, "").split(".").map(Number), pb = b.split(".").map(Number);
    for (var i = 0; i < Math.max(pa.length, pb.length); i++) {
      if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) > (pb[i] || 0);
    }
    return false;
  }
  setTimeout(function () {
    try {
      fetch("https://api.github.com/repos/Sen201410/senlink/releases/latest")
        .then(function (r) { return r.ok ? r.json() : null; })
        .then(function (rel) {
          if (!rel || !rel.tag_name || !newer(rel.tag_name, CURRENT)) return;
          var bar = document.createElement("div");
          bar.textContent = "发现新版本 " + rel.tag_name + "，点此下载";
          bar.style.cssText = "position:fixed;top:0;left:0;right:0;z-index:9999;background:#2563eb;color:#fff;" +
            "text-align:center;padding:10px;font-size:14px;cursor:pointer";
          bar.onclick = function () { window.open(rel.html_url, "_blank"); };
          document.body.appendChild(bar);
        }).catch(function () {});
    } catch (e) {}
  }, 1500);
})();
