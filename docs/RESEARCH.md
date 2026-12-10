# Android 浏览器远控的源码研究与架构

核查日期为 2026-12-09。本文的“源码核实”表示读到了相应版本的实现；“实测”另见独立测试报告。上游当日维护信息取自 GitHub 默认分支提交记录和归档状态，不能据此推断某个 MIUI 版本的行为、漏洞修复承诺或公网直连成功率。

## 候选工程与维护快照

| 候选 | 固定审阅版本 | 核查当日默认分支提交日期 | 结论 |
|---|---|---|---|
| ScreenStream 与 ScreenStreamWeb | [Android a7552677](https://github.com/dkrivoruchko/ScreenStream/tree/a7552677a77afc966f0cc27a777cacaf69973269)、[Web 5ebff7ad](https://github.com/dkrivoruchko/ScreenStreamWeb/tree/5ebff7ade7f315232b5768ca90fcf1ed710c869f) | 2026-12-03、2026-11-11，均未归档 | 手机和浏览器各自建立 PeerConnection，可直接参考视频路径。其采集依赖 MediaProjection，已审查的数据通道回调没有实现触控、文件和外部 APP API。 |
| scrcpy | [c939183a](https://github.com/Genymobile/scrcpy/tree/c939183a7cdca4599cee337e60bc0e147b6c9828) | 2026-11-19，未归档 | 采集、输入和旋转处理可借鉴。默认手机服务通过 ADB/shell 启动，配套桌面客户端使用自有传输。本工程未移植其完整采集、协议和传输栈。 |
| scrmux | [5d1f51d9](https://github.com/huonwe/scrmux/tree/5d1f51d9fd0e076aaf1713a3a5a3cbf42b98c95c) | 2026-12-08，未归档 | Go/Pion 端建立浏览器连接，Go 驱动接收 scrcpy/ADB 流；独立部署时该 Go 主机处在业务流中。本工程不引入其代码。 |
| libsu | 随 APK 使用 [6.0.0 / 8c3e80ff](https://github.com/topjohnwu/libsu/tree/8c3e80ffe466b89ff875471e542d77e6a1b480c5) | [默认分支 4910d8dc](https://github.com/topjohnwu/libsu/commit/4910d8dcc1ea3273246614b356fba56e1ce002a5)，2026-03-27，未归档 | 复用 core 与 service，支持 Root 进程生命周期和本地 Binder；应用负责连接状态、鉴权、重连和操作范围。 |
| webrtc-sdk Android | [v144.7559.15 / 0c62f604](https://github.com/webrtc-sdk/android/tree/0c62f604c97087664e412ec04e0ec79721a263b1) | [默认分支 bb65bd8b](https://github.com/webrtc-sdk/android/commit/bb65bd8b5e8289b86cbbb322c9825d682caed918)，2026-12-08，未归档 | 复用 Android AAR 的 WebRTC、ICE、数据通道及硬件编码接入，锁定版本与依赖哈希，升级须重跑浏览器和手机用例。 |

## 针对原需求 14 项的审查

| 项目 | 检查结果与工程决定 |
|---|---|
| 1. 源码公开程度 | ScreenStream 手机和 Web 工程、scrcpy 两端、scrmux 网关及驱动、libsu 库均有可审阅源码；ScreenStream 的 streaming/webrtc-runtime/src/main/jniLibs 单独提交了四种 ABI 的 libjingle_peerconnection_so.so，本工程不复用这批预编译库。实际选定的 Android 编码库单独追溯至打包方与核心提交。公开仓库只证明对应范围开放，发布物所有传递依赖的逐字节复现尚未完成。 |
| 2. 真正的 Root 被控端 | ScreenStream 的 WebRTC 投屏走 Android 录屏授权。scrcpy 默认走 ADB shell。scrmux 驱动依赖 ADB。libsu 明确提供独立 RootService，但只是一项本机能力。本工程由系统 Magisk 授权后使用该服务，普通进程保留网络。 |
| 3. 授权、进程和 IPC | libsu 6.0.0 的 RootService.bind 经 RootServiceManager.createBindTask/startRootProcess 启动 RootServerMain，由本地 Binder 提供窄接口。当前应用使用普通绑定、非导出特权服务并校验本地调用 UID。Root 授权不自动继承给浏览器或其他 APP。[RootService](https://github.com/topjohnwu/libsu/blob/8c3e80ffe466b89ff875471e542d77e6a1b480c5/service/src/main/java/com/topjohnwu/superuser/ipc/RootService.java) · [RootServiceManager](https://github.com/topjohnwu/libsu/blob/8c3e80ffe466b89ff875471e542d77e6a1b480c5/service/src/main/java/com/topjohnwu/superuser/internal/RootServiceManager.java) |
| 4. 捕获与输入 | scrcpy 的 ScreenCapture.start 接受 Surface，SurfaceEncoder 使用 MediaCodec 输入 Surface；Controller.injectTouch 管理多指并调用 Device.injectEvent。ScreenStream 的 WebRtcProjection 使用 MediaProjection 和 ScreenCapturerAndroid。本工程自写 Root 镜像与输入适配，保留用户授权的 MediaProjection 备用采集，并由 IME 提交中文。[ScreenCapture.java](https://github.com/Genymobile/scrcpy/blob/c939183a7cdca4599cee337e60bc0e147b6c9828/server/src/main/java/com/genymobile/scrcpy/video/ScreenCapture.java) · [SurfaceEncoder.java](https://github.com/Genymobile/scrcpy/blob/c939183a7cdca4599cee337e60bc0e147b6c9828/server/src/main/java/com/genymobile/scrcpy/video/SurfaceEncoder.java) · [Controller.java](https://github.com/Genymobile/scrcpy/blob/c939183a7cdca4599cee337e60bc0e147b6c9828/server/src/main/java/com/genymobile/scrcpy/control/Controller.java) |
| 5. 跨公网 P2P | ScreenStream 使用标准 ICE 协商，代码具备直接媒体传输的条件；部署环境和候选决定每次会话路径。scrcpy 缺乏浏览器 ICE 端点；scrmux 支持的是浏览器到其 Go 端点。不同 NAT、IPv6、移动运营商和防火墙须逐项测量。 |
| 6. 标准浏览器端点 | ScreenStream 的手机端 WebRtcClient.start 创建 PeerConnection 并 addTrack，网页 onHostOffer 处理 SDP、接收媒体。当前实现采用网页发起 SDP offer、手机应答，并将视频轨和数据通道归于同一会话。[WebRtcClient.kt](https://github.com/dkrivoruchko/ScreenStream/blob/a7552677a77afc966f0cc27a777cacaf69973269/streaming/webrtc/src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcClient.kt) · [webrtc.js](https://github.com/dkrivoruchko/ScreenStreamWeb/blob/5ebff7ade7f315232b5768ca90fcf1ed710c869f/src/client/static/src/webrtc.js) |
| 7. 网关或服务端转发 | ScreenStream 的 WebRTC 媒体端点可直接互通，信令服务协调连接。scrmux 的 nexus/webrtcHandshake.go::createPeerConnection 在 Go 进程建连，sdriver/scrcpy/driver.go::New 连接 ADB 驱动。若部署在云主机，媒体即通过该主机。我们的服务只有在授权会话进入显式显示的 TURN 路径时才中继业务。[scrmux 握手](https://github.com/huonwe/scrmux/blob/5d1f51d9fd0e076aaf1713a3a5a3cbf42b98c95c/nexus/webrtcHandshake.go) · [scrmux 驱动](https://github.com/huonwe/scrmux/blob/5d1f51d9fd0e076aaf1713a3a5a3cbf42b98c95c/sdriver/scrcpy/driver.go) |
| 8. 已实现能力 | 上述源码分别实现了投屏、USB/ADB 输入、WebRTC 网关或 Root IPC；ScreenStream 的 onDataChannel 记录事件，不能凭此认定已有触控。未找到经过证实同时满足全部需求的整套工程。候选 README 中的规划未计入实现能力。 |
| 9. 可复核符号路径 | 上表链接给出固定提交、源码文件、类和函数；屏幕授权补见 [WebRtcProjection.kt](https://github.com/dkrivoruchko/ScreenStream/blob/a7552677a77afc966f0cc27a777cacaf69973269/streaming/webrtc/src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcProjection.kt)。 |
| 10. 是否独立提取 | libsu、webrtc-sdk 按现有模块依赖直接集成。scrcpy 的捕获/输入与系统包装及协议存在耦合，采用小范围自写适配；ScreenStream 用于验证端点设计，scrmux 用于确认网关代价。后二者未作为库打包。 |
| 11. Android 13 / MIUI | 隐藏显示与输入 API、硬编支持、后台启动、首次解锁前私钥可用性、MIUI 省电、普通锁屏与无密码锁屏处理均依赖系统行为。安全锁屏保持系统控制。Android 13 受限电池模式会影响启动广播；MIUI 结果以实际测试记录为准。[Android 13 后台行为](https://developer.android.com/about/versions/13/behavior-changes-13#battery-resource-utilization) · [Direct Boot](https://developer.android.com/privacy-and-security/direct-boot) · [KeyguardManager](https://developer.android.com/reference/android/app/KeyguardManager) |
| 12. 许可与二开 | ScreenStream 两仓库 MIT；scrcpy 和 libsu Apache-2.0；scrmux AGPL-3.0，二开部署有相应源码提供义务，未引入。webrtc-sdk 打包工程 MIT，WebRTC 核心是 BSD 类许可，原生依赖另有声明。分发时按所用版本附原版权、许可、第三方声明，Apache 涉及修改时保留适用 NOTICE。[scrcpy 许可](https://github.com/Genymobile/scrcpy/blob/c939183a7cdca4599cee337e60bc0e147b6c9828/LICENSE) · [WebRTC 打包方声明](https://github.com/webrtc-sdk/android/blob/0c62f604c97087664e412ec04e0ec79721a263b1/Licenses/WEBRTC.md) |
| 13. 维护与代码质量 | 各仓库当日默认分支记录见上表。scrcpy 按采集、编码、输入拆分，提供清晰的参考边界；ScreenStream 手机端和 Web 端需协调版本；scrmux 的驱动与网关分开但运维需维护全链路。libsu、libwebrtc 的广泛系统交互需要版本钉住、设备回归和升级记录。没有对这些上游完成全库质量或安全审计。 |
| 14. 依赖、维护和风险 | WebRTC 原生库是 Android 包体和升级成本的大头；libsu 提权必须与联网进程隔离；Socket 信令需要会话鉴权、角色校验及凭据撤销；TURN 需要短期凭据、配额、项目级带宽上限和监测。Go 服务使用 pure-Go SQLite 与 WebSocket，独立数据卷，静态构建。发布服务的实际依赖声明见 [server/THIRD_PARTY_NOTICES.txt](../server/THIRD_PARTY_NOTICES.txt)。 |

## 商业机制与浏览器可用范围

Chrome Remote Desktop 公开的网络说明区分允许直连、STUN 穿透和 TURN 转发。Chromium 的 IsConnectionRelayed 检查选中候选对的任一端是否使用 relay。标准浏览器可采用 Trickle ICE、主机候选、STUN 映射、双方实际支持的 ICE-TCP 候选及 TURN/UDP、TCP、TLS。原生桌面产品可调用操作系统服务或使用安装于两端的自有网络栈；网页的网络权限限定在浏览器公开 API，本工程不引入桌面助手、局域网代理或虚拟组网。ICE 候选优先级由栈协商，各路径的真实成功率取决于接入条件。显示 LAN 或 WAN 必须有拓扑证据，host 对、IPv6 或 STUN 映射本身不足以断言范围。[Chrome Remote Desktop 网络指南](https://support.google.com/chrome/a/answer/16364503?hl=en) · [Chromium WebRTC transport](https://github.com/chromium/chromium/blob/cb0cdbc4258dde539a2e84f24533ce342d1c0445/remoting/protocol/webrtc_transport.cc) · [Trickle ICE](https://www.rfc-editor.org/rfc/rfc8838.html) · [统计接口](https://www.w3.org/TR/webrtc-stats/)

## 采用的架构与原生库追溯

```mermaid
flowchart LR
  B["桌面或移动 Chrome"] <-->|"HTTPS / WSS 身份与协商"| S["Go 协调服务 + SQLite"]
  A["Android 普通进程"] <-->|"WSS"| S
  A <-->|"本地 Binder / Surface"| R["授权 Root 助手"]
  B <-->|"WebRTC 视频、控制和文件"| A
  B <-->|"直连失败后的密文"| T["独立 coturn 服务"]
  T <-->|"密文"| A
```

- 普通进程与浏览器协商视频格式，手机使用 HardwareVideoEncoderFactory 和 SurfaceTexture 输入；Root 助手仅向传入 Surface 输出并执行预定义本机操作。目标是一次硬件编码；是否选中了 H.264、实际编码器及帧率应由两端运行时数据验证。源码没有给所有设备强制固定编码器名称。
- 依赖坐标为 io.github.webrtc-sdk:android:144.7559.15。发行说明将 Android 包装提交 0c62f604 明确映射到 WebRTC fork 的 30d5e63ae91da483e06577b5c35ee91cc5e5c3db。对本次两份 AAR 的 SHA-256 计算结果均为 FC7C8D027EB33860CCBB7847988F7F942D44A92D1F575348BBA6C0250CDE4071。AAR 包含 arm64-v8a、armeabi-v7a、x86、x86_64 的 libjingle_peerconnection_so.so。主交付 APK 选取 arm64。已核实版本、上游声明、ABI 及输入文件一致性，尚未从该提交重建并比对每个原生库。可复查固定版本构建脚本中的其他依赖和哈希。[版本说明](https://github.com/webrtc-sdk/android/releases/tag/v144.7559.15) · [对应核心源码](https://github.com/webrtc-sdk/webrtc/tree/30d5e63ae91da483e06577b5c35ee91cc5e5c3db) · [构建清单](../android/build_android.py)
- 控制鉴权由服务与手机共同执行。手机上由主人展示配对码并预授权外部调用包，外部包每次调用均核验 UID、包名和签名。WebRTC 加密仅覆盖已建立的端点链路；当前系统信任部署的 HTTPS/WSS 协调服务及其证书，未实现独立于协调服务的端到端身份指纹核验。TURN 中继不需要解码业务。
- 当前不对公网直连率、移动 Chrome 的媒体和文件兼容性、深度休眠唤醒率、72 小时待机能耗或生产限额给出未经测量的结果。上述指标、假设和真实系统状态以对应实测与回滚报告为准。
