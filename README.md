# 安防工具箱（anfang-toolbox）

[![build-apk](https://github.com/hswzj/anfang-toolbox/actions/workflows/build-apk.yml/badge.svg)](https://github.com/hswzj/anfang-toolbox/actions/workflows/build-apk.yml)

面向安防施工与运维的安卓工具，包名 `com.anfang.toolbox`。前端是 React 19 + Vite + TypeScript + Tailwind v4 + shadcn/ui，跑在自建的原生 WebView 壳里；安卓侧不走 Gradle，由 `build-apk.sh` 直接调 aapt2 / javac / d8 / zipalign / apksigner 打包。

![Ping](docs/screenshots/01-ping.png)

## 下载安装

- 安装包：见 [Releases](https://github.com/hswzj/anfang-toolbox/releases) 里最新的 `anfang-toolbox-<version>.apk`（debug 签名，仅供自用/内测）；应用内「在线更新」按钮可直接检测、下载并安装最新版本
- 支持 Android 7.0+（minSdk 24），主要验证机型 vivo X300（Android 17）

## 功能

- **设备发现**：局域网网段扫描，支持 ONVIF（WS-Discovery）、海康 SADP、品牌指纹三种探测方式；海康未激活设备在 IP 后标注「未激活」；列表支持多选，可对所选海康设备批量激活、批量改 IP、批量改密码
- **网络工具**：Ping、IP 地址扫描（MAC 采集 + 离线 OUI 厂商库 + 端口融合识别设备类型）、Tracert 路由、录像容量估算、WiFi 信号实时监测
- **在线更新**：优先从个人更新源（`http://<你的域名>:8088/anfang-tools/version.json`）与 GitHub Releases 并行检查、取版本号最高者，下载编译好的 APK 后用清单 `sha256` / `SHA256SUMS.txt` 校验完整性，再拉起系统安装；更新弹窗只显示版本信息与更新日志，不展示任何服务器地址
- **USB 采集**：UVC 采集卡取流预览（基于 UVCCamera），支持自适应 / 满屏、分辨率切换、截屏、录屏（帧级录制，画面里不含按钮和 HUD，落盘到相册 `Movies/安防工具箱`）
- **密码库**：常用设备默认口令速查
- **实时预览**：RTSP 子码流拉流

## 截图

vivo X300（1216×2640）真机运行，WiFi 名称与 MAC 已替换为示例值。

| Ping 探测 | WiFi 信号 |
| --- | --- |
| ![Ping](docs/screenshots/01-ping.png) | ![WiFi](docs/screenshots/02-wifi-signal.png) |

| 录像容量 | Tracert 路由 |
| --- | --- |
| ![容量](docs/screenshots/03-capacity.png) | ![Tracert](docs/screenshots/04-tracert.png) |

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

工具链：JDK 8、Android SDK build-tools 33.0.2。签名用仓库内 `security-toolbox-android/debug.keystore.b64`（base64 编码的 debug 证书，构建时还原到 `~/.android/debug.keystore`，`storepass` / `keypass` 均为 `android`，alias `androiddebugkey`），这样本地和 CI 出来的包签名一致，可以互相覆盖升级；想换自己的密钥时用 `ANFANG_KEYSTORE=/path/to/your.keystore` 覆盖。

也可以在 GitHub 上构建：`.github/workflows/build-apk.yml` 在推送 `v*` tag 或手动触发时自动装好 JDK 8 + build-tools 33.0.2，跑同一条 `build-apk.sh`，把 APK 作为 Actions 产物上传，打 tag 时还会自动建 Release 并附上安装包。

发布新版本时要做的：

1. 同步改 `AndroidManifest.xml` 的 `versionCode`/`versionName`、`Bridge.java` 的 `version()`、`build-apk.sh` 的 `VERSION`，打 `v<version>` tag 推送，CI 自动构建并发布 GitHub Release（兜底源）；
2. 把新 APK、`SHA256SUMS.txt` 和 `version.json` 放进 NAS 的 `/vol1/1000/AppUpdate/anfang-tools`（SMB 共享 `\\<NAS-IP>\AppUpdate\anfang-tools`），覆盖 `version.json` 即可让已装 1.13.4 及以后版本的用户收到更新；兼容清单（`apk` 写 `anfang-tools/<文件名>`、`sha_file` 写 `anfang-tools/SHA256SUMS.txt`）同时保存两份：`anfang-tools/version-compat.json` 作为母版留档，再复制到 `/vol1/1000/AppUpdate/version.json`，供 1.13.3 及以前内置旧地址的版本升级一次，之后新版本会自动使用新地址。注意兼容清单不能覆盖 `anfang-tools/version.json`（否则相对路径会解析成 `anfang-tools/anfang-tools/...`）。

个人更新源部署（飞牛 NAS，一次性）：

```bash
# 在飞牛 Docker 里跑一个只读 nginx，把 /vol1/1000/AppUpdate 发布到 NAS 的 8088 端口
docker run -d --name anfang-update --restart unless-stopped \
  -p 8088:80 \
  -v /vol1/1000/AppUpdate:/usr/share/nginx/html:ro \
  -v /vol1/1000/AppUpdate/.nginx/default.conf:/etc/nginx/conf.d/default.conf:ro \
  docker.m.daocloud.io/library/nginx:alpine
```

路由器上做端口映射：**外部 8088（TCP）→ 内网 `<NAS-IP>:8088`**；域名通过 DDNS 指向公网 IPv4 后，任何网络下访问 `http://<你的域名>:8088/anfang-tools/version.json` 即可拿到清单（App 默认内置了这个地址，见 `Updater.java` 的 `DEFAULT_PRIMARY`）。`version.json` 为简洁清单格式（`version` / `note` / `apk` / `size` / `sha256`，APK 与 `SHA256SUMS.txt` 写相对文件名、按清单地址解析）：

```json
{
  "version": "1.13.4",
  "tag": "v1.13.4",
  "published_at": "2026-12-25T22:36:00+08:00",
  "note": "更新说明",
  "apk": "anfang-toolbox-1.13.4.apk",
  "size": 1861019,
  "sha256": "<64 位 sha256>",
  "sha_file": "SHA256SUMS.txt"
}
```

注意：`/vol1/1000/AppUpdate` 及 `anfang-tools` 目录默认权限 `700`，nginx worker 需要能进入，至少 `chmod o+rx /vol1/1000/AppUpdate /vol1/1000/AppUpdate/.nginx /vol1/1000/AppUpdate/anfang-tools` 并让清单/APK 文件 `o+r`。

## 版本

当前 **v1.15.0**（versionCode 95，minSdk 24，targetSdk 36）：

- **天视通摄像头自动识别**：扫描阶段匿名请求 ONVIF `GetDeviceInformation`（只读），读出制造商、型号、固件和序列号；天视通型号（TD/TB/TH/TW/TR 前缀）即使制造商只返回 `ONVIF-IPNC` 也能识别，手机端 IP 地址下方显示「品牌 · 型号」

v1.14.1（versionCode 94）：

- **天视通球机连接即重启修复**：ONVIF 连接阶段不再发送空 `<tds:SetUser/>` 写探测（天视通固件会因此整机重启）；连接流程只发只读请求，TP-Link / 水星等不支持改密码的机型仍按厂商隐藏改密入口
- **海康激活状态标识**：设备发现时读取海康 SADP 应答里的 `<Activated>`（没有 SADP 时再查 `/SDK/activateStatus`），未激活设备在 IP 地址后面直接显示橙色「未激活」标识，批量操作弹窗里也同步显示；批量激活成功后即时去掉标识，无需重新扫描；未知状态不误标

v1.13.9（versionCode 92）：

- **设备列表多选 + 批量操作**：设备发现页每行可勾选，支持全选（只选摄像头）；选中后底部出现「批量激活 / 批量改 IP / 批量改密码」，按所选设备地址顺序逐台执行并实时显示每台进度与结果，非海康设备自动跳过并标记
- **批量激活**：未激活的海康设备走 ISAPI 激活（`/ISAPI/Security/challenge` RSA-1024 取挑战 → `/ISAPI/System/activate` AES-128-ECB 写入），统一设置管理员密码，激活后自动用新密码回连校验
- **批量改 IP**：按「起始 IP」顺序顺延分配新地址（默认取所选设备最大 IP 的下一台，并避开所选设备与手机自身地址），写入 `/ISAPI/System/Network/interfaces/1` 后自动重启并轮询新 IP 直到上线；弹窗内实时预览每台分配结果，起始 IP 与现有设备或本机冲突时直接拦截
- **批量改密码**：留空「当前管理员密码」时自动用本机已保存的密码逐一尝试；`PUT /ISAPI/Security/users/1` 带 `loginPassword` + `password` 写入，改完自动用新密码回连校验
- **批量弹窗输入体验**：弹窗全程贴合键盘上方的可见区域（按 visualViewport 定位与限高），字段多时可滚动、底部按钮始终可点；IP / 掩码 / 网关输入框调起数字键盘（带小数点）并聚焦全选，避免中文输入法把 IP 变成拼音；管理员密码等字段改用普通文本框，避免部分机型安全键盘在弹窗里无法唤起
- **登录页常用密码修复**：标签直接显示密码本身（预设项也显示对应密码，不再显示 `admin` 之类的备注），点按仍同时填入用户名与密码

v1.13.8（versionCode 91）：

- **海康摄像头无需再建 ONVIF 用户**：海康（品牌识别为 HIKVISION / DS- 型号）现在直接走管理员账号 RTSP 直连 `/Streaming/Channels/101`，画面出来后用 ISAPI 读取编码、OSD、灯光、维护等参数；不再第一步先走 ONVIF（海康新固件的 ONVIF 只认网页「集成协议」里单独建的 ONVIF 用户，admin 不能直接用）
- **直连失败才回退 ONVIF**：只有管理员账号 RTSP 被拒时，才用同一套账号再试一次 ONVIF（兼容用户填的是 ONVIF 用户的情况）；两边都拒才回登录页报认证失败
- **认证被拒后不再换路径重试**：RTSP 返回 401 时不再尝试 102 或其它候选路径，避免多次错误密码触发摄像头锁定
- **参数读取说明**：海康 ISAPI 未读到参数时提示用设备管理员密码重试；无 ONVIF 时隐藏依赖 ONVIF 的「网络」页签

v1.13.7（versionCode 90）：

- **认证失败后不再连续探测多条码流地址**：原来登录失败会并发探测十几条 RTSP 路径，每条都触发一次 401，容易被摄像头判定为暴力破解并锁定来源 IP（TP-LINK 等设备连续失败后会锁定约 30 分钟）；现在任意一条路径明确 401 即停止剩余探测
- **登录失败提示更准确**：提示改为「设备拒绝认证：密码可能不对，或连续失败过多已被临时锁定（约 30 分钟，断电重启可立即解除）」；被锁期间即使密码正确也会返回 401
- **品牌识别补充**：名称含 `TP-IPC` 的设备归为 TP-LINK，直接按 `/stream1` 取流

v1.13.6（versionCode 89）：

- **登录页常用密码只显示密码**：摄像头登录页的常用密码标签原来显示的是备注（自动保存时备注等于用户名，导致一排全是 `admin`）；现在自己保存/自动记录的直接显示密码本身，预设项仍显示名称（如 `海康默认`，点按填入 admin/admin）；点按标签照旧同时填入用户名与密码，早期已保存记录无需重新录入

v1.13.4（versionCode 87）：

- **设备发现只在打开 App 时自动扫描一次**：每次打开 App 首次进入设备发现页自动扫描；之后切到其它页面再回来不再重复扫描，直接显示上次结果，需要重扫时手动点「开始扫描」
- **扫描提速**：WS-Discovery 与海康 SADP 组播探测并行发送，收到首包后静默 550ms 即提前收尾（最长 1.8s）；组播应答的设备先单独快速测端口并立即显示（SADP 应答的海康设备直接按型号信息出结果，不再等 HTTP/RTSP 指纹）；网段内其余地址改用非阻塞 `SocketChannel + Selector` 一次性并发探测全部端口（每批最多 640 个连接，单批超时 300ms），HTTP/RTSP 指纹超时同步缩短；`logcat` 的 `AnFangBridge` 会输出 `scan discovery / scan ports / scan done` 各阶段耗时
- **更新源迁移**：个人更新源清单地址改为 `http://<你的域名>:8088/anfang-tools/version.json`，APK、`SHA256SUMS.txt`、`version.json` 统一放进 NAS 的 `/vol1/1000/AppUpdate/anfang-tools`；根目录 `version.json` 保留一份指向 `anfang-tools/` 的兼容清单，内置旧地址的 1.13.3 及更早版本可平滑升级

v1.13.3（versionCode 86）：

- **个人更新源优先 + GitHub 兜底**：并行请求飞牛 NAS 的 `version.json` 与 GitHub `releases/latest`，取版本号最高的一个；版本相同时优先个人源，个人源连不上/缺文件时自动用 GitHub。清单兼容 GitHub Release 资产结构和简洁 `version.json` 两种格式
- **更新弹窗**：只显示当前版本、最新版本、安装包与更新日志（不展示任何服务器地址）；下载后按清单内联 `sha256` 或 `SHA256SUMS.txt` 校验，不匹配直接丢弃并报错
- **应用内安装修复**：改用 `PackageInstaller` 会话直接把 APK 字节流写入系统安装会话，不再把 `content://` 交给各家 ROM 的安装器（修复 vivo 等机型点击安装提示「解析软件包时出现问题」）；顺带修复 `UpdateFileProvider` 的 URI 双斜杠归一化问题
- **缓存修正**：10 分钟检查缓存只在「缓存记录的当前版本 == 正在运行的版本」时复用，升级后不再弹出旧的版本提示

v1.13.2（versionCode 85，内部测试版）/ v1.13.1（versionCode 84）/ v1.13.0（versionCode 83）：

- 引入个人更新源与 GitHub 双源并行检查、更新弹窗改版（隐藏更新源、只留更新日志）、修复弹窗在窄屏上宽度溢出

v1.12.1（versionCode 81）：

- 在线更新流程验证版本（基于 v1.12.0，移除临时诊断日志）

v1.12.0 内容（versionCode 80）：

- **IP 扫描 MAC 设备识别**：扫描过程中读取内核 `/proc/net/arp` 邻居表并叠加海康 SADP 组播回报的 MAC/型号；内置离线 IEEE OUI 库（`security-toolbox-android/assets/oui.tsv`，MA-L/MA-M/MA-S 共 48919 条），按 MAC 前缀定位厂商，再结合开放端口、网关地址与 SADP 型号推断设备类型（摄像机 / NVR / 路由器 / 交换机 / 打印机 / NAS / 电脑 / 手机 / 门禁 / IoT），展示 MAC、厂商、识别依据与可信度；对本地管理位为 1 的随机 MAC 自动降可信度，不误判厂商
- **在线更新**：顶栏新增更新入口，冷启动自动检查（10 分钟节流），手动检查强制刷新；读取 `api.github.com/repos/hswzj/anfang-toolbox/releases/latest`，比对版本号后下载最新 APK，校验 `SHA256SUMS.txt`，经 `UpdateFileProvider` 授权拉起系统安装器；Android 8+ 无「安装未知应用」权限时自动跳转设置页

v1.11.9 内容（versionCode 79）：

- **启动自动扫描当前网段**：每次打开应用进入设备发现页自动开始扫描，不再展示上次缓存的设备列表；扫描范围默认取本机当前联网网段 `x.y.z.1 - x.y.z.254`
- **网络工具跟随当前网段**：Ping 探测默认目标改为当前网段网关 `x.y.z.1`，IP 地址扫描默认范围改为 `x.y.z.1-254`；取不到当前网段时回退 `192.168.1.x`

v1.11.8 内容（versionCode 78）：

- **Ping 次数可自定义**：10 次（默认）/ 20 / 30 / 50 / 自定义（1–500）四档下拉 + 包数输入框；原生 `Bridge.ping` 的包数上限从 16 提到 500
- **修复假丢包**：原先每个包单独起一个 `ping -c 1` 进程，Android 上反复建 socket 会让网关回包偶发被丢，实测 50 包出现 10%~15% 的「假丢包」；改成**单个 `ping -c N -i 0.2 -W 2` 进程连续发包**后，与电脑端结果一致（30 包 0% 丢失）。默认目标地址改为 `192.168.1.1`（网关）
- **延迟 / 丢包图表**：新增 `src/pages/Tools/sections/PingChart.tsx`，每包一根竖柱——延迟按档配色（≤20ms 绿 / ≤60ms 黄绿 / ≤120ms 琥珀 / ≤250ms 橙 / >250ms 红），丢包画红色虚线柱，虚线 avg 标注平均值，右上显示丢包率与峰值；未发出的包只留底部细灰条
- **六宫格统计**：已发送 / 已接收 / 丢包率 / 最小 / 平均 / 最大，实时随包刷新
- 控件布局：次数 + 包数一行，开始 / 清空一行，窄屏不再挤压换行

v1.11.7 内容（versionCode 77）：

- **亮色主题**：新增 `src/lib/theme.ts`，`<html data-theme="light">` 全套浅色变量，头部日月切换按钮，状态栏颜色跟随；WebView 每次启动本地服务端口变化会导致 localStorage 按 origin 丢失，改用原生 prefs（`AndroidBridge.theme()` / `setTheme()`）兜底，冷启动也保持亮色
- **UVC 预览页重做**：按比例自适应 / 满屏；左侧竖排控制条（返回 / 截屏 / 录屏 / 分辨率 / 满屏），右上 HUD 显示 `宽×高 · Nfps · MJPEG`；点屏幕显示、再点隐藏、5 秒无操作自动隐藏
- **帧级录屏**：新增 `UvcGlPipe.java`（EGL14 + OES 着色器 + 双 EGLSurface），采集卡画面一帧画两路——一路进屏幕 SurfaceView，一路进 `MediaCodec` 编码器，所以录出来的只有纯视频帧，按钮 / HUD 不会入画；`录屏` 按钮点击开始并显示红色计时 `● mm:ss`，再点停止；停止后经 `MediaStore` 落盘到相册 `Movies/安防工具箱`，App 私有目录只做临时文件
- 去掉旧的 MediaProjection 录屏路径（不再需要系统「录制或共享屏幕」授权）；`PreviewRecorder.java`、`CaptureService.java` 暂留作死代码
- 移除画面调节面板（亮度 / 对比度 / 曝光等 UVC 控件探测），控制条更精简
- 网络工具页按钮描边体系（`.tools-page` / `.tool-tab` / `.tool-btn`）；全面屏适配 `applySystemBarInsets()`；Ping 控件行可换行、按钮可压缩；WiFi 详情窄屏单列

## 已知问题

vivo 系 ROM 给「视频类」USB 设备授权前强制要求调用方已持有 `CAMERA` 权限，否则 `requestPermission` 毫秒级返回 false。已在进入采集页前先申请相机权限（`ensureCameraThenStart()`），实测可正常弹窗并取流。

## 免责声明

本项目公开仅供学习交流与自有设备运维使用，请勿用于对未授权设备的扫描、探测、口令尝试或配置修改。
