#!/usr/bin/env python3
"""Patch exported UI (assets/index.html) for native VPN bridge. Idempotent-ish:
run on a fresh export; asserts each replacement hits exactly once."""
import base64, re, sys, pathlib

root = pathlib.Path(__file__).parent
html_path = root / "app/assets/index.html"
bridge = (root / "app/assets/bridge.js").read_text()
html = html_path.read_text()

if "__senlinkBuildConfig" in html:
    print("already patched"); sys.exit(0)

m = re.search(r'data:application/javascript;base64,([A-Za-z0-9+/=]+)', html)
assert m, "bundle script not found"
js = base64.b64decode(m.group(1)).decode()

def rep(old, new):
    global js
    assert js.count(old) == 1, f"patch target count {js.count(old)}: {old[:80]}"
    js = js.replace(old, new)

# 1) toggleConnect: demo setTimeout -> native start/stop, register hook
rep(
    'P=async()=>{if(w)return;if(m){',
    'P=async()=>{window.__senlinkHook={setConnected:y,setConnecting:E,setSession:M,toast:se,log:Q};if(w)return;if(m){'
)
rep(
    'se("已断开");return}',
    'se("已断开"),window.SenLinkNative&&SenLinkNative.stopVpn&&SenLinkNative.stopVpn();return}'
)
rep(
    'setTimeout(()=>{E(!1),y(!0),M({start:Date.now(),up:0,down:0,upRate:340000,downRate:2200000,hist:[]}),S(Date.now()),se("已连接 "+target.name)},900)',
    '(()=>{try{if(!window.SenLinkNative||!SenLinkNative.startVpn)throw new Error("原生桥不可用");'
    'SenLinkNative.startVpn(window.__senlinkBuildConfig(r,target),target.name)}'
    'catch(err){E(!1),se("连接失败"),Q("连接失败: "+(err&&err.message||err),"warn")}})()'
)

# 1b) version strings: export carries 1.0.1, bump to 1.1 (about + side + badge)
assert js.count('children:"SenLink 1.0.1"') == 2, js.count('children:"SenLink 1.0.1"')
assert js.count('className:"verbadge",children:"1.0.1"') == 1
js = js.replace('children:"SenLink 1.0.1"', 'children:"SenLink 1.1"').replace('className:"verbadge",children:"1.0.1"', 'className:"verbadge",children:"1.1"')

# 1c) link parser: keep host header / alpn / insecure / obfs-password
rep('extra:{uuid:vr(c.username),security:p.security||"",network:p.type||"tcp",sni:p.sni||"",path:p.path||"",flow:p.flow||"",fp:p.fp||"",pbk:p.pbk||"",sid:p.sid||""}',
    'extra:{uuid:vr(c.username),security:p.security||"",network:p.type||"tcp",sni:p.sni||"",path:p.path||"",flow:p.flow||"",fp:p.fp||"",pbk:p.pbk||"",sid:p.sid||"",hostHeader:p.host||"",alpn:p.alpn||"",insecure:p.insecure||p.allowInsecure||""}')
rep('extra:{password:vr(c.username),sni:p.sni||p.peer||"",network:p.type||"tcp",path:p.path||""}',
    'extra:{password:vr(c.username),sni:p.sni||p.peer||"",network:p.type||"tcp",path:p.path||"",fp:p.fp||"",alpn:p.alpn||"",insecure:p.insecure||p.allowInsecure||"",hostHeader:p.host||""}')
rep('extra:{password:vr(c.username),sni:p.sni||"",obfs:p.obfs||"",insecure:p.insecure||""}',
    'extra:{password:vr(c.username),sni:p.sni||"",obfs:p.obfs||"",obfsPassword:p["obfs-password"]||"",insecure:p.insecure||"",alpn:p.alpn||""}')

# 1d) Clash YAML / sing-box JSON parsers: keep reality/ws/grpc/obfs fields
clash_js = (root / "parser_clash.js").read_text().strip()
singbox_js = (root / "parser_singbox.js").read_text().strip()
js2, n = re.subn(r'function JP\(r\)\{.*?\}function Yy', lambda m: clash_js + 'function Yy', js, count=1, flags=re.S)
assert n == 1, "JP replace failed"
js = js2
js2, n = re.subn(r'function P5\(r\)\{.*?\}function e2', lambda m: singbox_js + 'function e2', js, count=1, flags=re.S)
assert n == 1, "P5 replace failed"
js = js2

# 2) traffic interval: fake random -> native traffic if present
rep(
    'let _e=(Me,$e)=>Math.max(0,Math.min($e,Me+(Math.random()-0.46)*$e*0.22)),Re=_e(Te.downRate||2200000,14000000),le=_e(Te.upRate||340000,2400000);'
    'return{...Te,downRate:Re,upRate:le,down:Te.down+Re,up:Te.up+le,hist:[...Te.hist.slice(-39),{up:le,down:Re}]}',
    'let nt=window.__senlinkTraffic||{up:Te.up,down:Te.down,upRate:0,downRate:0};'
    'return{...Te,downRate:nt.downRate,upRate:nt.upRate,down:nt.down,up:nt.up,hist:[...Te.hist.slice(-39),{up:nt.upRate,down:nt.downRate}]}'
)

new_b64 = base64.b64encode(js.encode()).decode()
html = html[:m.start(1)] + new_b64 + html[m.end(1):]

# 2b) plain-HTML update-check CURRENT overwrites .verbadge; keep it in sync
assert html.count('var CURRENT = "1.0.1"') == 1, "CURRENT count"
html = html.replace('var CURRENT = "1.0.1"', 'var CURRENT = "1.1"')

# 2c) subscription fetch UA version
assert html.count('SenLink/1.0.1 ') == 1, "UA version count"
html = html.replace('SenLink/1.0.1 ', 'SenLink/1.1 ')

# 3) inject bridge script before bundle script tag
idx = html.find('<script src="data:application/javascript;base64,')
assert idx > 0
html = html[:idx] + "<script>\n" + bridge + "\n</script>\n" + html[idx:]
html_path.write_text(html)
print("patched", len(html))
