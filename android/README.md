# Android 被控端与独立调用示例

目标机是 Android 13 / MIUI 14。正式连接使用 HTTPS 和 WSS，媒体和控制在手机和浏览器的 WebRTC 连接中传输。被控端包名为 `dev.lowlatency.remote`，接口示例包名为 `dev.lowlatency.sample`。两者可独立安装、单独签名。

## Windows 构建

安装 JDK 17、Python 3.8 以上、Android SDK Platform 36.1 与 Build Tools 36.1.0。从本目录运行：

```powershell
py -3 build_android.py --work C:\remote-control-work\android-build
```

脚本将依赖缓存与两个独立开发签名留在指定工作目录，在 `dist/` 生成 arm64-v8a 的 `app-debug.apk` 和 `sample-debug.apk`，并执行 APK 签名验证。用 `--abi all` 生成多架构被控端；`--sdk`、`--platform` 和 `--build-tools` 可指定已安装 SDK。依赖均按版本和 SHA-256 验证；构建脚本只会下载依赖，不会操作手机。开发签名仅供隔离测试，同一工作目录可生成原安装的签名兼容升级。正式发布需使用专用的发布签名并自行保管密钥。

另附 Android Gradle 工程，可将 `android/` 直接导入支持 AGP 8.13.2 的 Android Studio，安装 Android SDK Platform 36 后执行 `gradle :app:assembleDebug :sample:assembleDebug`。本仓库的可重复 Windows 验证入口是上面的 Python 脚本，避免依赖系统已安装的旧版 Gradle。

部署方可通过手工构建参数 `--signal-origin https://remote.example.org` 或 Gradle 属性 `-PremoteSignalOrigin=https://remote.example.org` 预设本部署的可信 HTTPS 根地址。示例域名需要换成实际部署域名，非默认端口要保留。省略该参数会生成自托管版，主人在手机上仅需填写一次服务地址。普通 APK 信任系统 CA；手工构建的 `--debug-ca` 仅允许 `localhost` 或 `127.0.0.1`，仅在这些主机名下信任指定测试公钥。

## 初次使用

1. 核对两个新包名与现有安装无冲突。打开被控端，点击“启用远控”并允许前台服务通知。自托管版首次填写协调服务的 HTTPS 根地址后点击“保存地址并启用”。手机通过 Android Keystore 加密保存一个随机的 32 字节安装密钥，再向此 HTTPS 服务自动登记。网络中断时以同一密钥重试。设备访问令牌也加密存入应用私有的设备加密存储。原有安装升级会沿用已登记的服务地址和设备凭据。
2. 在控制端 Chrome 打开配对首页显示的完整 HTTPS 地址，输入手机上的八位数字。保留开头的零。受保护的配对卡会在收到已授权会话后退到后台，确认页面离开才开始共享和接收控制。配对码两分钟到期，可在手机上点击“重新获取配对码”。后台待机不会生成新码。高级设置内的授权、目录和输入法配置只能在手机操作；展开时暂停远控，收起即返回配对首页。
3. 首次需要本机主人给予该包的 Root 授权。屏幕通过本地私有 Binder 助手取得 Surface，不能获得 Root 采集时，可在设置界面预先授予一次系统录屏作为备用。该备用许可在进程结束或系统撤销后需重新取得。普通网络进程不提供 shell 或 ADB 端点。
4. 通过系统目录选择器选择一个共享目录，切换后上一个授权将释放。仅收发所选目录的直接子文件；已存在同名文件会被拒绝，上传校验成功后将临时文档改名。目录提供者需支持创建、删除、改名及查询大小。网络或文件校验失败会终止当前文件，重试从头开始。
5. 需要中文和混合文字时，在手机自愿启用并选择“远控文字输入”输入法。远控仅向当前编辑控件提交文字。通过系统输入法选择器可恢复原输入法。内建测试界面提供计数按钮和独立编辑框。
6. 网页断开后释放采集、编码和会话唤醒锁，启用中的设备继续等待信令。通知、手机页面和获准外部 APP 都可停止当前服务。主人可在高级设置单独选择“开机时自动启用远控”。新安装默认关闭，旧版升级保留原有开机意图。开机开关关闭时仍可由授权 APP 按需调起。撤销浏览器配对会停止本次服务，并在协调器上撤销授权。

首页可查看最近 120 条本机事件，记录请求启停、协调器上下线、会话和 Root 检查结果。诊断不记录屏幕、输入文字、短码或连接密钥。无人值守前在高级设置使用一次“检查或授权 Root”，并确认已开启通知。网络、Root 授权、屏幕锁与系统后台限制都会影响实际可控性。“协调服务在线”表示设备已接入信令，首帧和操作回显由会话实际验证。

0.3.1 会记住首次启用意愿。被控进程正常退出后，从桌面打开即可恢复待机。系统设置中的“强行停止”会让包进入停止状态，需要用户重新打开。App 内的“停止远控”会清除本次运行和打开页面时恢复的意愿，之后可手动重新启用。下次手机开机是否启动由 App 内的开机开关决定。

这台 Redmi 在 MIUI 单应用“自启动”开启且被控包获 Android 电池优化豁免时，已授权的普通后台调用方成功从冷进程启动服务，手机保持桌面。首次配置可通过“高级设置 → 本应用系统设置”查看 MIUI 自启动，在“高级设置 → 电池优化设置”确认该包的豁免，返回后核对“电池优化已豁免”。该设置下的待机耗电仍待测量。[三组系统设置的实测结果](../docs/OPERATIONS.md#无人值守待机)

已认证会话可请求系统点亮手机、解除无凭据锁屏。设置了 PIN、图案或密码时会向浏览器报告需要在手机上解锁。进入活动会话后才持有短租约屏幕锁；退出、撤销或失联会释放。使用手机热点时，如果没有常规 Wi-Fi 传输且识别到带地址的热点接口，WebRTC 使用原生接口枚举；其他网络保留 Android 网络变更监控。可在手机设置启用仅含候选类型、传输、计数和状态的 ICE 诊断，日志标签为 `RemoteIce`；项目 localhost 调试默认启用。

## 外部接口

启用同一个本机诊断开关后，`RemoteWake` 标签会为每次唤醒写入结构化 JSON。用同一 `attempt` 合并 `start` 与 `verify`，在实际调用系统接口时还会出现 `request_dismiss` 及 `dismiss_callback`。最终结果 `already_interactive_unlocked` 是发起时已解锁，`woke_without_dismiss` 是唤醒过程中未调用解除锁屏，`unlocked_after_dismiss` 是调用后已复核屏幕可交互且锁屏已解除。每条记录只包含状态和本进程序号。

服务组件是 `dev.lowlatency.remote/.ApiService`，AIDL 包名为 `dev.lowlatency.remote`。从 `app/src/main/aidl/dev/lowlatency/remote/IRemoteControl.aidl` 引入接口。客户端在包可见性清单声明目标包，并以显式 ComponentName 绑定。样例已包含这些配置。首次在被控端输入并确认外部应用包名和当前签名指纹。变更签名后须重新授权。

| 方法 | 行为 |
|---|---|
| `start()` | 幂等启用已配置服务地址且获本机通知许可的设备。首次启用自动完成登记。后台调用若受到系统限制，会返回启动异常。 |
| `stop()` | 停止当前服务并终止连接、采集和编码。下次开机遵循主人设置的独立开关。 |
| `getStatus()` | UTF-8 JSON，包含 `version`、`enabled`、`autoStartOnBoot`、`running`、`coordinatorConnected`、`readyForConnection`、`sessionActive` 和 `lastError`。仅查询状态时可创建 Binder 服务，无需采集屏幕或请求 Root。 |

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

遇到网页看不到设备，检查 HTTPS 入口、前台通知和手机事件日志。收到“device-unavailable”时先核对手机在线状态和网络，再查看手机是否停在高级设置、日志或系统授权页面。手机主人退出这些页面后可重新连接。日志可区分等待本机解锁、亮屏超时、缺少采集权限和视频轨已就绪。缺少采集权限时，可在高级设置检查 Root 授权或重新授予系统录屏。目录变成只读时重新选择共享目录。中文输入需要网页完成输入法组合并在 Android 有可编辑焦点。各系统状态的实际效果见[实测报告](../docs/TEST-REPORT.md)。

结束隔离测试时先撤销浏览器授权、停用服务、释放已选目录和示例调用方授权，再按测试记录卸载本次新安装的独立包；卸载会清除本机配对资料。勿卸载测试前已有的同名包。通过 Android 系统设置手动恢复测试期间由主人选用的输入法。服务器端设备身份的保留或移除须由协调服务管理员单独处理。

## 依赖

依赖坐标见 `app/build.gradle`，SHA-256 见 `build_android.py`。WebRTC 原生 Android 二进制来自 webrtc-sdk Maven 发行版，libsu 负责本机 RootService，Java-WebSocket 负责 WSS，SLF4J 为其日志 API。分发 APK 时应随附 `third-party/`，其中包含这些版本的许可声明和 WebRTC 的组件许可清单。[WebRTC SDK](https://github.com/webrtc-sdk/android) · [libsu](https://github.com/topjohnwu/libsu) · [Java-WebSocket](https://github.com/TooTallNate/Java-WebSocket) · [SLF4J](https://www.slf4j.org/license.html)
