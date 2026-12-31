# SenLink

自己用的安卓代理客户端。界面是单个 HTML 文件，套了个 WebView 壳，底下跑 sing-box 内核（libbox），走 Android 的 VpnService。

仓库里没有订阅，也没有节点。libbox.aar 也没放进来，要自己编译，下面写了怎么弄。

## 下载

APK 在 `releases/senlink.apk`，也可以去 Releases 页下。版本一直叫 1.0，修 bug 只涨内部的 versionCode（现在 108），这样能直接覆盖安装。只支持 arm64，系统要 Android 8 以上。

校验和在 `releases/SHA256SUMS.txt`。

## 能干什么

主页一个大按钮连/断，第一次会弹系统的 VPN 授权。速率和曲线是内核报的真实流量。模式有规则、全局、直连，切换在订阅卡上面。

订阅可以贴链接、粘内容、选文件，也可以从剪贴板读。通用订阅、Clash YAML、sing-box JSON、单节点链接都能认，协议包括 vmess、vless、trojan、ss、hysteria2、tuic。解析都在手机本地做，不往外传。

节点页按地区分组，带国旗。可以收藏、搜索、按协议筛、测延迟、自动选优。延迟是发 HTTPS 请求估的，不算准，看看就行。

规则页能改分流规则，也能自己加。设置里有深浅主题、强调色、出口 IP、运行日志，还有导入导出。节点链接、Clash 配置、sing-box 配置都能导出，完整备份也能。

底栏四个图标，页面可以左右滑。

## 目录

```
senlink/
├── web/index.html        界面单文件，桥脚本已经注入
├── app/
│   ├── AndroidManifest.xml
│   ├── assets/index.html 打进 APK 的那份，和 web/index.html 一样
│   ├── assets/bridge.js  节点转 sing-box 配置，状态回传界面
│   ├── res/              图标
│   └── src/com/senlink/app/
│       ├── MainActivity.java       WebView 壳、JS 桥、VPN 授权
│       └── SenLinkVpnService.java  VpnService 和 libbox 对接
├── patch_ui.py           新界面导出后跑这个，把桥接回去
├── build.sh              打包脚本，不用 Gradle
├── LICENSE
└── README.md
```

`web/index.html` 直接用浏览器打开也能看。订阅数据存在本地存储里，换浏览器或者重装就得重新导入。

## 自己打包

链路很土：javac、d8、aapt2、zipalign、apksigner，一步步来。

先准备这几样：

- libbox.aar。拿 Go 1.26、Android NDK r28 和 SagerNet 的 gomobile fork 编译 sing-box 的 `experimental/libbox`，只编 arm64。tags 用 with_gvisor、with_quic、with_utls、with_clash_api、http2legacy、badlinkname、tfogo_checklinkname0，ldflags 里要加 `-checklinkname=0`，不加编不过。编完解压到 `core/libbox-aar/`，里面要有 classes.jar 和 jni/arm64-v8a/libbox.so。
- JDK 17
- Android SDK 的 build-tools 34.0.0 和 platform android-34。可以用 `ANDROID_HOME` 指定位置，也可以把 `sdk/` 直接放在仓库根目录。
- zip 命令

然后：

```bash
bash build.sh
```

出来的是 `senlink.apk`，包名 `com.senlink.app`，大概 20MB。

签名第一次跑会自动生成一个 debug keystore。真要发给别人用，换自己的 keystore，自己收好，别提交进仓库。签名换了就没法覆盖升级旧包。

## 几个要注意的

只编了 arm64，别的架构装不了。geosite-cn 和 geoip-cn 规则集打包在 APK 里，本地加载，不用联网下。

sing-box 是 GPLv3-or-later，带 libbox 分发的话得守它的许可。

订阅链接在 App 里走原生 HTTP 拉，带 clash 的 UA。证书按系统校验，自签证书过不了。拉不下来就粘贴内容或者选文件导入。用浏览器开界面时还是会碰到跨域问题。

这东西就是自己写着玩、学界面的。拿自己的订阅用，规矩自己看着办。

## 许可

[MIT](LICENSE) © Sen201410
