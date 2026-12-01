# FreeHarmonyPrint

一个免费的、开源的手机打印工具，目标是替代需要付费的 PrintHand：把文档按 **Brother / Lenovo GDI 激光打印机**协议编码后，直接通过 **RAW 9100** 发给深蓝大道等网络打印服务器。

针对设备：**联想 M7400 Pro**（与兄弟 DCP-7080 同平台，耗材 LT2451/TN2325 通用），经打印服务器 `192.168.1.222:9100` 打印。

## 实现原理

- 协议栈：PJL + PCL + Brother 私有压缩栅格流，独立实现，参考开源项目 [brlaser](https://github.com/pdewacht/brlaser)（GPL-2.0-or-later）的公开协议文档。
- 渲染：把文字 / 图片 / PDF 页渲染为 A4 300 dpi 的 1-bit 位图。
- 传输：TCP socket 直连打印服务器 9100 端口。
- 不依赖任何厂商私有库，也不需要 root。

## 功能

- 打印测试页
- 打印文字（自动换行）
- 打印图片（自动缩放居中）
- 打印 PDF（最多前 10 页）
- 自定义打印服务器 IP / 端口
- **接收 WPS / 微信等应用的分享，直接发起打印**（文字 / 图片 / PDF，支持多文件）
- **接收「用其他应用打开」的 PDF / 图片**（微信文件常用这种方式）

## 编译好的 APK

本项目提供两个已签名的 APK，按手机系统版本选择其一安装：

- **`FreeHarmonyPrint-release.apk`**：最低 Android 7.0（API 24），常规版
- **`FreeHarmonyPrint-api23.apk`**：最低 Android 6.0 / 6.0.1（API 23），兼容老机型

两者功能完全相同，只是最低系统版本不同。包名和签名一致，同一台手机装其中一个即可，后装的会覆盖先装的。均约 1.6 MB。

- **签名**：v2 + v3，已通过 `apksigner verify`
- **签名 keystore**：`C:\Users\10616\.workbuddy\toolchain\freeharmonyprint.keystore`
  - 别名 `print`，keystore 密码与 key 密码均为 `123456`
  - 以后升级版本请用同一 keystore 签名，否则手机会认为是不同应用

## 重新构建

本机已准备好完整工具链（无需 Android Studio）：

- JDK 17：`C:\Users\10616\.workbuddy\toolchain\jdk-17.0.2`
- Gradle 8.5：`C:\Users\10616\.workbuddy\toolchain\gradle-8.5`
- Android SDK 34 + Build Tools 34.0.0：`C:\Users\10616\.workbuddy\toolchain\android-sdk`

```bash
export JAVA_HOME="C:/Users/10616/.workbuddy/toolchain/jdk-17.0.2"
export PATH="$JAVA_HOME/bin:/c/Users/10616/.workbuddy/toolchain/gradle-8.5/bin:$PATH"
gradle -p "C:/Users/10616/WorkBuddy/2026-12-01-11-10-28/FreeHarmonyPrint" assembleRelease --no-daemon
```

AGP 版本为 8.3.2（与 Gradle 8.5 匹配），仓库已改用阿里云镜像，避免 Maven Central 不可达。未签名产物在 `app/build/outputs/apk/release/app-release-unsigned.apk`，签名命令：

```bash
apksigner sign --ks <keystore> --ks-key-alias print \
  --ks-pass pass:123456 --key-pass pass:123456 \
  --out FreeHarmonyPrint-release.apk app-release-unsigned.apk
```

## 安装到鸿蒙手机

- **鸿蒙 7 / HarmonyOS NEXT（纯血鸿蒙）**：先安装 **卓易通**，再把签好的 APK 交给卓易通安装运行。
- **老版 HarmonyOS 4.x / EMUI**：可直接安装 APK。

手机必须与打印服务器在同一局域网（同网段、非访客网络、未开 AP 隔离）。

## 使用

1. 首次打开 App，确认 IP 是 `192.168.1.222`、端口 `9100`，并点“打印测试页”验证链路。
2. 之后在 WPS / 微信里分享内容到本 App，会**自动开始打印**，无需再进 App 点按钮。

### 从 WPS 分享

- 打开文档 → **分享 / 发送** → 系统分享面板里选 **FreeHarmonyPrint**。
- 若是 Word / Excel / PPT，先在 WPS 里 **输出为 PDF**，再分享这个 PDF。
- 也可以把 WPS 里已经打开的图片直接分享。

### 从微信分享

- **图片 / 文件**：打开图片或 PDF → 右上角 `···` → **用其他应用打开** → 选 **FreeHarmonyPrint**（微信文件通常走这个入口，而不是系统分享面板）。
- **文字**：长按文字 → 全选 → 分享 / 更多 → 选 **FreeHarmonyPrint**。
- 微信可能会提示“由第三方应用打开”，确认即可。

### 分享后的界面

- App 会显示“收到分享：文字 xx 字 / 图片 x 张 / PDF x 个 —— 正在打印”和实时状态。
- 如果 IP 填错了，改好后点 **重新打印分享内容** 即可重发，无需回到微信重新分享。
- 多张图片会打印成多页；多个 PDF 会依次打印。

## 双网协同（政务走流量 + 打印走 WiFi）

针对 **e人E本平板 + 移动政务 App（gov.microcental.cmp）** 的场景：WiFi 连本地路由器下的打印服务器，移动数据（政务专网 APN）访问 `10.100.253.81` 的致远 OA。Android 6.0 只能有一个默认网络，WiFi 一开就会把政务流量也抢走，导致政务 App 连不上。

本 App 内置 **VpnService 分流** 解决此问题，实测两个需求可同时工作：

- 原理：App 建立一个本机 VPN 隧道，通过 `addRoute` 只接管政务服务器网段（`10.100.253.0/24`），并用绑定到**移动数据网络**的 socket 把流量转发到真实服务器；打印服务器 `192.168.1.x` 不匹配路由规则，仍走 WiFi。
- 只放行政务 App 的流量进入隧道（`addAllowedApplication`），其他 App 完全不受影响。
- 用户态 TCP 代理：自行解析 IPv4/TCP，为每个连接建立经移动数据的 socket，处理三次握手、序列号、校验和，双向转发。

### 使用方法

1. 平板同时连上 WiFi（打印用）和移动数据（政务专网），确认两张网都在。
2. 打开本 App，滚到 **双网协同** 区域，确认政务服务器网段是 `10.100.253.0/24`（如实际地址不同请修改）。
3. 点 **启动网络分流**。首次会弹出系统 VPN 授权框，点 **确定**（永久授权，可随时在 设置→VPN 撤销）。
4. 启动后状态栏出现 VPN 图标，`NetSplitVpnService` 在前台运行。
5. 此时政务 App 可正常访问内网，同时本 App 的打印功能照常（测试页已验证）。
6. 不需要时点 **停止网络分流** 即可完全恢复。

> 提示：若政务服务器不在 `10.100.253.0/24`，把输入框改成实际网段即可（前缀固定 /24）。可用 `ip route get <服务器IP>` 或抓政务 App 的连接确认目标 IP。

## 已知限制（首版）

- 这是**分享接收式**打印，不是 Android 系统级打印服务；不能替代系统“打印”菜单，也不支持后台静默打印——分享时 App 会前台打开并自动打印。
- 分享进来的 Word / Excel / PPT 暂不支持，需先另存为 PDF。
- 微信对文件外链到第三方 App 有时效限制：分享进来后请尽快打印，不要长时间停留在后台。
- **鸿蒙 NEXT 注意**：如果手机上的微信 / WPS 是**鸿蒙原生版**，它们不会把内容分享到卓易通里的 Android App。需要在**卓易通内安装并运行 Android 版微信 / WPS**，再从其内部发起分享；或在 WPS 里把文档另存为 PDF 后，用本 App 自带的“打印 PDF”按钮选择该文件。
- 只做单面、A4、300 dpi；不支持自动双面、扫描、墨量状态。
- PDF 只取前 10 页；大 PDF 在低配手机上可能内存不足。
- 协议来自逆向与开源实现，不同固件可能有差异；如打不出来请先用测试页定位问题。

## 验证

`verify_encoder.py` 是协议编码器的独立参考实现与往返测试：随机生成 2000 组差分行和 500 组绝对行，编码后解码还原，全部通过。运行：

```bash
python verify_encoder.py
```

## 许可

本项目采用 **GPL-2.0-or-later**。协议实现参考了 brlaser，归属与许可说明见 [NOTICE.md](NOTICE.md) 和 [LICENSE](LICENSE)。
