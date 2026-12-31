# SenLink

安卓原生（Material 3 / HyperOS）风格的代理客户端：单文件 Web 界面 + WebView 壳 + sing-box 内核（libbox）+ Android VpnService，自用。

> 连接走真实 VPN：界面把选中节点/模式/规则生成 sing-box 配置，经 JS 桥传给原生层，libbox 起 tun 入站。仓库不含任何订阅、节点或账号信息，也不含 libbox.aar 本体（需按下方步骤自编译）。

## 下载

- APK：`releases/SenLink-1.0.apk`（版本定版 1.0，内部 versionCode 107；arm64-v8a，minSdk 26 / targetSdk 34）
- 说明：后续修 bug 不升显示版本号，仍为 1.0，仅内部 versionCode 递增以便覆盖升级。本包含订阅链接原生拉取（绕开 WebView 跨域，证书按系统校验）、局域网端口输入框布局修复、本地 DNS 改走系统通道修复连接后流量不起表、模式切换上移至订阅卡上方、底栏改为纯图标。
- 校验和：`releases/SHA256SUMS.txt`

## 功能（界面层）

- 主页：大圆连接钮（真实 VPN 连接 / 断开，首次弹系统 VPN 授权）、速率卡片与曲线（内核实时流量）、订阅卡、规则 / 全局 / 直连模式切换
- 订阅管理：多订阅导入 / 切换 / 更新 / 重命名 / 删除，自动识别流量与到期信息
  - 导入方式：订阅链接、粘贴内容、本地文件、剪贴板
  - 本地解析：通用订阅（base64）、Clash YAML、sing-box JSON、单节点链接（vmess / vless / trojan / ss / hysteria2 / tuic 等）
  - 解析全程在本机完成，不上传、不内置任何订阅
- 节点页：按地区分组、国家旗帜、收藏、模糊搜索、协议筛选、排序、延迟测速（HTTPS 探测估算）、自动选优
- 规则页：分流规则与自定义规则编辑
- 设置页：更多功能（测速 / 出口 IP / 导入导出 / 运行日志）、深浅主题、强调色
- 导出：节点链接、Clash 配置、sing-box 配置、完整备份 / 恢复
- 四页横向滑动切换，底部胶囊导航跟随滑动

## 目录结构

```
senlink/
├── web/index.html        # 界面单文件（已注入原生桥脚本）
├── app/
│   ├── AndroidManifest.xml
│   ├── assets/index.html # 与 web/index.html 相同，打包进 APK 的副本
│   ├── assets/bridge.js  # 节点转 sing-box outbound + 配置生成 + 状态回传
│   ├── res/              # 自适应图标（前景/背景/monochrome）+ 各密度 PNG
│   └── src/com/senlink/app/
│       ├── MainActivity.java       # WebView 壳 + JS 桥 + VPN 授权
│       └── SenLinkVpnService.java  # VpnService + libbox PlatformInterface
├── patch_ui.py           # 把桥脚本注入新导出的界面并接通连接钮
├── build.sh              # 无 Gradle 手工打包脚本
├── LICENSE
└── README.md
```

界面是单个自包含 HTML 文件：直接用浏览器打开 `web/index.html` 就能看。数据保存在浏览器 / WebView 的本地存储里，刷新或重装后需重新导入订阅。

## 构建 APK

不需要 Gradle，手工链路：`javac → d8 → aapt2 → zipalign → apksigner`。

前置条件：

- libbox.aar：用 Go 1.26 + Android NDK r28 + SagerNet gomobile fork 自编译 sing-box
  `experimental/libbox`（arm64，tags: with_gvisor,with_quic,with_utls,with_clash_api,http2legacy,badlinkname,tfogo_checklinkname0，
  ldflags 需 `-checklinkname=0`），解压到 `core/libbox-aar/`（含 classes.jar 与 jni/arm64-v8a/libbox.so）
- JDK 17
- Android SDK build-tools 34.0.0 与 platform android-34
  （用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 指定，或把 `sdk/` 放在仓库根目录）
- `zip` 命令

```bash
bash build.sh
```

产物 `senlink.apk`（包名 `com.senlink.app`，minSdk 26 / targetSdk 34，arm64-v8a，约 20MB）。

签名：首次运行自动生成 `build/debug.keystore` 自签 debug 密钥（密码取环境变量 `SENLINK_KEYSTORE_PASS`）。正式分发请换自己的 keystore 并妥善保管，不要提交到仓库——换签名后无法覆盖升级旧包。

## 说明与限制

- 仅 arm64-v8a；geosite-cn / geoip-cn 规则集已打包进 APK 本地加载。
- sing-box 为 GPLv3-or-later，链接 libbox 的分发需遵守其许可。
- 订阅链接在 App 内走原生 HTTP 拉取（带 clash UA，证书按系统校验、不信任自签证书）；证书有问题或拉取失败时可用粘贴 / 文件导入。浏览器直接打开界面时仍受 CORS 影响。
- 延迟测速是 HTTPS 探测估算，不代表节点真实延迟。
- 本项目仅供学习界面设计与 WebView 打包，勿用于任何违规用途；使用自己的订阅时请遵守当地法律法规与服务条款。

## 许可

[MIT](LICENSE) © Sen201410
