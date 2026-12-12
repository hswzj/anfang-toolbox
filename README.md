# 安防工具箱（anfang-toolbox）

面向安防施工与运维的安卓工具，包名 `com.anfang.toolbox`。前端是 React 19 + Vite + TypeScript + Tailwind v4 + shadcn/ui，跑在自建的原生 WebView 壳里；安卓侧不走 Gradle，由 `build-apk.sh` 直接调 aapt2 / javac / d8 / zipalign / apksigner 打包。

## 功能

- **设备发现**：局域网网段扫描，支持 ONVIF（WS-Discovery）、海康 SADP、品牌指纹三种探测方式
- **网络工具**：Ping、IP 地址扫描、Tracert 路由、录像容量估算、WiFi 信号实时监测
- **USB 采集**：UVC 采集卡取流预览（基于 UVCCamera）
- **密码库**：常用设备默认口令速查
- **实时预览**：RTSP 子码流拉流

## 目录

```
security-toolbox/            前端工程
  src/                       React 源码（pages / components / lib）
  public/                    静态资源
security-toolbox-android/    安卓壳工程
  src/com/anfang/toolbox/    MainActivity、LocalServer、Bridge、Onvif、Isapi、RtspClient 等
  src/com/serenegiant/usb/   UVCCamera USB 采集
  native-libs/               arm64-v8a 的 libusb / libuvc / libjpeg-turbo / libUVCCamera
  build-apk.sh               打包脚本：aapt2 → javac(jdk8) → d8 → zipalign → apksigner
  AndroidManifest.xml        包名、版本、权限
```

## 构建

```bash
# 前端
cd security-toolbox && npm install && npm run build

# 安卓安装包（脚本会先重跑前端构建，再把 dist 拷进 assets/www）
cd security-toolbox-android
TARGET_SDK=36 ./build-apk.sh
adb install -r build/anfang-toolbox-<version>.apk
```

工具链：JDK 8、Android SDK build-tools 33.0.2、debug keystore（`storepass` / `keypass` 均为 `android`，alias `androiddebugkey`）。

## 版本

当前 **v1.11.1**（versionCode 72，minSdk 24，targetSdk 36）：

- 网络工具页新增按钮描边体系（`.tools-page` / `.tool-tab` / `.tool-btn`），按钮不再和卡片同色
- 全面屏适配：`MainActivity.applySystemBarInsets()` 按 systemBars + displayCutout 设内边距，标题不再被状态栏压住
- Ping 控件行可换行、按钮可压缩，「清空」不再溢出屏幕
- WiFi 详情窄屏单列，`5220 MHz`、`WiFi 6 (802.11ax)` 等数值不再被截断

## 已知问题

vivo 系 ROM 屏蔽了第三方 App 的 USB 主机设备授权通道：UVC 采集卡 MS2109（`534d:2109`）的 `requestPermission` 毫秒级返回 false，USB 采集在该机型上不可用。替代方案是走 RTSP 子码流网络预览。

## License

私有项目，未经授权请勿分发。
