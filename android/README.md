# Android 被控端与独立调用示例

目标机是 Android 13 / MIUI 14。正式连接使用 HTTPS 和 WSS，媒体和控制在手机和浏览器的 WebRTC 连接中传输。被控端包名为 `dev.lowlatency.remote`，接口示例包名为 `dev.lowlatency.sample`。两者可独立安装、单独签名。

App 内 Java 流程可从 `ctx.vision()` 使用逐像素查找和文字轮廓匹配。[接口选择、示例与真机测量](../docs/IMAGE-MATCHING.md)

## 代码结构

被控端位于 [app/src/main/java/dev/lowlatency/remote/](app/src/main/java/dev/lowlatency/remote/)。以下目录对应实际 Java 包，共同构建成一个被控端 APK。独立调用示例仍由 [sample/](sample/) 构建。

| 包 | 负责什么 | 主要入口 |
| --- | --- | --- |
| [engine](app/src/main/java/dev/lowlatency/remote/engine/) | 定义流程契约、单次运行上下文、计时、异步任务和子进程生命周期 | `AutomationModule`、`AutomationContext`、`WorkflowTasks` |
| [automation](app/src/main/java/dev/lowlatency/remote/automation/) | 管理页、流程注册、计划与队列、执行器、电源协调和图文同步 | `AutomationRegistry`、`AutomationScheduler`、`AutomationRunner`、`AutomationSync` |
| [workflows](app/src/main/java/dev/lowlatency/remote/workflows/) | 三个可运行的内置流程及其本机交互测试画面 | `FrameCheckWorkflow`、`DemoWorkflow`、`WorkflowDemo` |
| [control](app/src/main/java/dev/lowlatency/remote/control/) | 设备上线与待机、信令、WebRTC 会话、编码与中继、文件传输 | `AgentService`、`RtcSession`、`FileTransfer` |
| [device](app/src/main/java/dev/lowlatency/remote/device/) | 远控与自动化共用的系统能力，包括 Root 绑定、屏幕镜像、输入、唤屏和图检 | `RootBridge`、`ScreenCaptureService`、`ScreenController`、`ImageInspector` |
| [common](app/src/main/java/dev/lowlatency/remote/common/) | 复用 HTTP、JSON、存储、设备身份、日志和界面控件 | `Http`、`Json`、`Store`、`DeviceKey`、`EventLog`、`ConsoleUi` |

根包保留启动页、外部服务、输入法、文字辅助和广播接收器等 Android 组件入口。组件声明见 [AndroidManifest.xml](app/src/main/AndroidManifest.xml)，外部 Binder 接口仍为 [IRemoteControl](app/src/main/aidl/dev/lowlatency/remote/IRemoteControl.aidl)。

一次流程从 `AutomationScheduler` 领取任务开始。`AutomationRunner` 通过注册表找到模块，为本轮创建 `AutomationContext`，并在结束时收回任务、子进程和采集订阅。流程通过上下文操作设备，执行结果由运行器交给调度与同步层。人工远控和流程可以共享一个屏幕镜像，各自管理输入与订阅。

新增流程时，在 [workflows](app/src/main/java/dev/lowlatency/remote/workflows/) 中实现 [AutomationModule](app/src/main/java/dev/lowlatency/remote/engine/AutomationModule.java)，在 [AutomationRegistry](app/src/main/java/dev/lowlatency/remote/automation/AutomationRegistry.java) 导入并注册。流程标识用于关联已有计划和运行记录，发布后应保持稳定。[完整代码示例](../docs/AUTOMATION.md#新增一个-java-模块)

## Windows 构建

安装 JDK 17、Python 3.8 以上、Android SDK Platform 36.1 与 Build Tools 36.1.0。从本目录运行：

```powershell
py -3 build_android.py --work C:\remote-control-work\android-build
```

脚本将依赖缓存与两个独立开发签名留在指定工作目录，在 `dist/` 生成 arm64-v8a 的 `app-debug.apk` 和 `sample-debug.apk`，并执行 APK 签名验证。用 `--abi all` 生成多架构被控端；`--sdk`、`--platform` 和 `--build-tools` 可指定已安装 SDK。依赖均按版本和 SHA-256 验证；构建脚本只会下载依赖，不会操作手机。开发签名仅供隔离测试，同一工作目录可生成原安装的签名兼容升级。正式发布需使用专用的发布签名并自行保管密钥。

另附 Android Gradle 工程，可将 `android/` 直接导入支持 AGP 8.13.2 的 Android Studio，安装 Android SDK Platform 36 后执行 `gradle :app:assembleDebug :sample:assembleDebug`。本仓库的可重复 Windows 验证入口是上面的 Python 脚本，避免依赖系统已安装的旧版 Gradle。

部署方可通过手工构建参数 `--signal-origin https://remote.example.org` 或 Gradle 属性 `-PremoteSignalOrigin=https://remote.example.org` 预设本部署的可信 HTTPS 根地址。示例域名需要换成实际部署域名，非默认端口要保留。省略该参数会生成自托管版，主人在手机上仅需填写一次服务地址。普通 APK 信任系统 CA；手工构建的 `--debug-ca` 仅允许 `localhost` 或 `127.0.0.1`，仅在这些主机名下信任指定测试公钥。

### 本机回归

在 `android/` 目录下使用 JDK 17 和 Python 3.10+ 运行以下命令。视频测试的依赖目录与上面的构建工作目录对应，使用自定义 `--deps` 时请换成相同路径。各组测试在临时目录编译，不需要连接手机。

```powershell
py -3 tests/architecture.py
py -3 tests/automation/run.py
py -3 tests/standby/run.py
py -3 tests/standby/power_test.py
py -3 tests/video/run.py --deps C:\remote-control-work\android-build\dependencies
py -3 tests/relay/run.py
```

真机测试使用独立包和临时环境，步骤见 [设备验证说明](tests/phone/README.md)。

## 初次使用

1. 核对两个新包名与现有安装无冲突。打开被控端，点击“启用远控”并允许前台服务通知。自托管版首次填写协调服务的 HTTPS 根地址后点击“保存地址并启用”。手机通过 Android Keystore 加密保存一个随机的 32 字节安装密钥，再向此 HTTPS 服务自动登记。网络中断时以同一密钥重试。设备访问令牌也加密存入应用私有的设备加密存储。原有安装升级会沿用已登记的服务地址和设备凭据。
2. 在控制端 Chrome 打开服务的网页入口。启用正式登录入口时，在手机显示的 HTTPS 服务根地址后加 `/new_rc`，先登录，再输入手机上的八位数字，保留开头的零。Android 内配置的仍是服务根地址。配对码两分钟到期，可在手机上点击“重新获取配对码”。配对卡显示时有系统截屏保护，已配对的浏览器连入时，手机先把该页退到后台。展开“高级设置”或打开“查看事件日志”会隐藏配对卡。两页都可以留在前台等待连接，也可在控制会话中浏览。
3. 首次需要本机主人给予该包的 Root 授权。屏幕通过本地私有 Binder 助手取得 Surface，不能获得 Root 采集时，可在设置界面预先授予一次系统录屏作为备用。该备用许可在进程结束或系统撤销后需重新取得。普通网络进程不提供 shell 或 ADB 端点。
4. 通过系统目录选择器选择一个共享目录，切换后上一个授权将释放。仅收发所选目录的直接子文件；已存在同名文件会被拒绝，上传校验成功后将临时文档改名。目录提供者需支持创建、删除、改名及查询大小。网络或文件校验失败会终止当前文件，重试从头开始。
5. Android 13 及以上可在 App 高级设置进入系统无障碍设置，启用“远控文字输入辅助”，保留日常键盘。Android 10–12 可在高级设置打开输入法设置，启用“远控文字输入”，再用“选择文字输入法”选中它。两种方式都需要先在被控画面点进可编辑的输入框，再在网页发送文字。可用高级设置里的本机测试画面验证。
6. 网页断开后立即释放远控订阅、编码和媒体连接，最多保留 5 分钟供快速重连。期间重连会取消原定息屏，本机接手操作也会取消这次自动锁屏。到期后若无自动化在线需求则关闭信令与前台服务，释放屏幕锁和会话使用的 Root 助手。长待机由系统持有单次 `ELAPSED_REALTIME_WAKEUP` 闹钟，目标每 10 分钟检查一次服务器登记。检查到人工唤醒请求会开启 5 分钟信令窗口。网络失败仍检查本机计划。停止远控会撤销闹钟。主人可单独选择“开机时自动启用远控”。新安装默认关闭，旧版升级保留原有开机意图。

   在「高级设置」中，「开机自启时打开个人热点」默认勾选，随「开机时自动启用远控」生效。开机时通过已授权的 Root 助手打开系统个人热点，沿用手机保存的名称和密码。热点已开启时直接跳过，正在开启时只等待确认。每次开机仅执行一轮。日常唤醒、重连和覆盖安装均不会重新开启手动关闭的热点。可在本机事件日志查看结果。

7. 首页「自动化流程」可启用内置模块，添加开机随机区间、每日时间或跟随计划。流程使用 Root 镜像，远控的系统备用录屏许可无法替代它。可先用「屏幕采集自检」测试，再运行「本机交互测试」或[流程编写示例](app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java)。后者包含并行图检、异步、单调计时和子进程管理。[使用步骤、公共接口和电源状态图](../docs/AUTOMATION.md)

首页的“查看事件日志”可查看最近 120 条本机事件，记录请求启停、协调器上下线、会话和 Root 检查结果。点击“刷新日志”可读取最新事件。诊断不记录屏幕、输入文字、短码或连接密钥。无人值守前在“高级设置”的“系统权限”下使用一次“检查或授权 Root”，并确认已开启通知。修改开机选项、授予外部应用权限、变更共享目录或进入系统授权页时，请先断开浏览器会话，在手机上操作。授权提示结束后可以留在高级设置中重新连接。网络、Root 授权、屏幕锁与系统后台限制都会影响实际可控性。顶部的“协调服务已连接”表示手机已接入信令，浏览器连入后会显示“控制会话进行中”，首帧和操作回显由会话实际验证。

0.3.1 会记住首次启用意愿。被控进程正常退出后，从桌面打开即可恢复待机。系统设置中的“强行停止”会让包进入停止状态，需要用户重新打开。App 内的“停止远控”会清除本次运行和打开页面时恢复的意愿，之后可手动重新启用。下次手机开机是否启动由 App 内的开机开关决定。

这台 Redmi 在 MIUI 单应用“自启动”开启且被控包获 Android 电池优化豁免时，已授权的普通后台调用方成功从冷进程启动服务，手机保持桌面。首次配置可通过“高级设置 → 本应用系统设置”查看 MIUI 自启动，在“高级设置 → 电池优化设置”确认该包的豁免，返回后核对“电池优化已豁免”。该设置下的待机耗电仍待测量。[三组系统设置的实测结果](../docs/OPERATIONS.md#无人值守待机)

已认证会话可请求系统点亮手机、解除无凭据锁屏。设置了 PIN、图案或密码时会向浏览器报告需要在手机上解锁。活动会话和断开后的短暂重连窗口可以持有屏幕锁；进入待机或主动停用后释放。使用手机热点时，如果没有常规 Wi-Fi 传输且识别到带地址的热点接口，WebRTC 使用原生接口枚举；其他网络保留 Android 网络变更监控。可在手机设置启用仅含候选类型、传输、计数和状态的 ICE 诊断，日志标签为 `RemoteIce`；项目 localhost 调试默认启用。

从 0.3.4 起，视频连接建立或控制通道打开时，手机会主动提交当前画面并请求关键帧，静止页面也能发出首帧。配套网页等待首帧显示后才开放操作。直连或中继画面停住时，网页会对照手机的采集、编码计数和浏览器实际显示进度，按退避间隔请求关键帧。持续无新画面时可请求重建 Root 屏幕镜像，手机只在没有手指按住时执行。旧网页仍可使用原有控制通道，手机旧版本需要升级才能响应新的刷新请求。[画面恢复协议](../PROTOCOL.md#video-recovery-on-the-control-channel)

从 0.3.5 起，已连接时一次点击或滚动结束后，手机会再向编码器提交一次最新画面，避免低帧率采样漏掉界面最后一次变化。默认在画面停止变化 320 毫秒后提交，低帧率时相应延后。手机在画面持续静止和等待远程连接期间不会周期性抓图。

0.3.6 还会在点击等操作成功后检查 Root 采集源是否产生了新画面。如果采集停在旧纹理，客户端可以在没有活动触点时把系统镜像接到新的采集表面，随后对首个有效画面请求关键帧。重复编码上一张图也会产生新的视频帧，因此网页在处理输入后的停帧时会同时核对真实采集进度。

## 外部接口

0.3.3 的“检查或授权 Root”会绑定实际用于采屏的本机助手，并核对其进程 UID。已授权 Root 的设备可直接采屏。日志会分别记录 Root shell 未获授权、助手绑定失败和系统屏幕镜像建立失败。

协调器给出同一 HTTPS 主机、同一端口的 TURN/TLS 地址时，中继协商还可通过本机回环连接使用 Android 系统 TLS。该连线校验服务器证书链及主机名，只在本次中继会话中开放，结束后释放。网页和手机可以通过同一个公网 TCP 443 端口完成中继连接。

启用同一个本机诊断开关后，`RemoteWake` 标签会为每次唤醒写入结构化 JSON。用同一 `attempt` 合并 `start` 与 `verify`，在实际调用系统接口时还会出现 `request_dismiss` 及 `dismiss_callback`。最终结果 `already_interactive_unlocked` 是发起时已解锁，`woke_without_dismiss` 是唤醒过程中未调用解除锁屏，`unlocked_after_dismiss` 是调用后已复核屏幕可交互且锁屏已解除。每条记录只包含状态和本进程序号。

服务组件是 `dev.lowlatency.remote/.ApiService`，AIDL 包名为 `dev.lowlatency.remote`。从 `app/src/main/aidl/dev/lowlatency/remote/IRemoteControl.aidl` 引入接口。客户端在包可见性清单声明目标包，并以显式 ComponentName 绑定。样例已包含这些配置。首次在被控端输入并确认外部应用包名和当前签名指纹。变更签名后须重新授权。

| 方法 | 行为 |
|---|---|
| `start()` | 幂等启用已配置服务地址且获本机通知许可的设备。首次启用自动完成登记。后台调用若受到系统限制，会返回启动异常。 |
| `stop()` | 停止当前服务并终止连接、采集和编码。下次开机遵循主人设置的独立开关。 |
| `getStatus()` | UTF-8 JSON，包含 `version`、`enabled`、`autoStartOnBoot`、`running`、`coordinatorConnected`、`readyForConnection`、`sessionActive`、`automationRunning`、`deepStandby` 和 `lastError`。仅查询状态时可创建 Binder 服务，无需采集屏幕或请求 Root。 |

示例调用代码在 `sample/src/main/java/dev/lowlatency/sample/SampleActivity.java`。AIDL 方法在每次调用时检查 Binder UID、该 UID 唯一所属包及其当前签名，未经授予会抛出 `SecurityException`。断开绑定无需停止远控服务。

已有的 Activity 或 Service 可复用 [RemoteStarter.java](sample/src/main/java/dev/lowlatency/sample/RemoteStarter.java) 从无界面入口显式绑定。首次须在被控端授权调用包及其签名。将类和同版 AIDL 放入调用工程，保留前述包可见性声明。示例的“启动”按钮也使用这一入口。

```java
RemoteStarter request = RemoteStarter.startAndAwaitReady(this, 30_000L, (outcome, detail) -> {
    // 回调在主线程执行。READY 时 detail 是包含 readyForConnection=true 的状态 JSON。
    android.util.Log.i("RemoteStart", outcome.name());
});
// 把 request 存在调用组件中，组件销毁或用户取消时调用 request.cancel()。
```

调用最多发送一次启动请求，随后等待 `readyForConnection`。就绪返回 `READY`，已有控制会话返回 `BUSY`。系统拒绝绑定时返回 `BIND_REJECTED`。读取状态无权、Binder 断开或状态格式不兼容返回 `AIDL_ERROR`。远端启动方法抛出拒绝异常返回 `START_REJECTED`。等待期间停止、超过时限和调用方取消分别返回 `STOPPED`、`TIMEOUT`、`CANCELLED`。结束时释放本次绑定。取消只结束等候，已提交的远控启动可继续。后台能否绑定并启动仍取决于系统是否允许请求。

## 隔离验证、升级与卸载

先核对当前包的应用 ID、签名和授权，再安装新包。生产签名升级应先验证已配对设备与共享目录授权能否延续。使用分享方网络与两部移动设备测试信令、真正的公网直连和中继；USB localhost 模式只用于本机互通。

遇到网页看不到设备，检查 HTTPS 入口、前台通知和手机事件日志。收到“device-unavailable”时先核对手机在线状态和网络。若正在检查 Root、选择共享目录或确认授权，请在手机上完成或取消，返回被控端后再从网页重连。普通高级设置和事件日志页可以保持打开。日志可区分等待本机解锁、亮屏超时、缺少采集权限和视频轨已就绪。缺少采集权限时，可在高级设置检查 Root 授权或重新授予系统录屏。目录变成只读时重新选择共享目录。中文输入需要网页完成输入法组合并在 Android 有可编辑焦点。各系统状态的实际效果见[实测报告](../docs/TEST-REPORT.md)。

结束隔离测试时先撤销浏览器授权、停用服务、释放已选目录和示例调用方授权，再按测试记录卸载本次新安装的独立包；卸载会清除本机配对资料。勿卸载测试前已有的同名包。通过 Android 系统设置手动恢复测试期间由主人选用的输入法。服务器端设备身份的保留或移除须由协调服务管理员单独处理。

## 依赖

依赖坐标见 `app/build.gradle`，SHA-256 见 `build_android.py`。WebRTC 原生 Android 二进制来自 webrtc-sdk Maven 发行版，libsu 负责本机 RootService，Java-WebSocket 负责 WSS，SLF4J 为其日志 API。分发 APK 时应随附 `third-party/`，其中包含这些版本的许可声明和 WebRTC 的组件许可清单。[WebRTC SDK](https://github.com/webrtc-sdk/android) · [libsu](https://github.com/topjohnwu/libsu) · [Java-WebSocket](https://github.com/TooTallNate/Java-WebSocket) · [SLF4J](https://www.slf4j.org/license.html)
