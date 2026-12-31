# SenLink

自己用的代理 app，安卓的。

界面就一个 HTML，套 WebView。内核 sing-box。

## 下载

Releases 里下 senlink.apk，或者 `releases/senlink.apk`。

版本一直 1.0。修 bug 不改版本号，能覆盖装。

arm64 only，安卓 8+。

## 用

贴订阅链接导入。Clash、sing-box、单节点都行。

vmess / vless / trojan / ss / hysteria2 / tuic。

规则、全局、直连，三个模式。

订阅存手机本地。仓库里没节点，没订阅。

## 打包

要 libbox.aar，自己编。Go 1.26 + NDK r28，gomobile 编 sing-box 的 libbox，只编 arm64。tags: with_gvisor, with_quic, with_utls, with_clash_api。ldflags 加 `-checklinkname=0`，不加过不了。

编完解到 `core/libbox-aar/`。

再装 JDK 17、build-tools 34、platform 34。

```bash
bash build.sh
```

没 Gradle，纯 javac + d8 + aapt2 手搓的。

签名第一次自动生成 debug 的。发别人换自己的，别提交。

## 其他

规则集打包在 apk 里，不用联网下。

订阅走原生 HTTP 拉，自签证书过不了。拉不动就粘贴导入。

sing-box 是 GPL，带 libbox 分发注意许可。

## 许可

MIT © Sen201410
