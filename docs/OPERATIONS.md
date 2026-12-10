# 使用、运维与外部接口

## 安装、升级与停用

1. 核对目标设备、现有包名与签名，测试优先在专门创建的测试应用和新共享目录内进行。手机被控端和外部调用示例是两个包。标准浏览器访问 HTTPS 根地址，无需安装主控程序。独立调试 APK、常规 Android Gradle 工程和 Windows 可复现的构建方法见 [Android 工程说明](../android/README.md)。
2. 在获准的隔离主机上先检查端口与已有服务。模板默认只发布到 127.0.0.1，使用独立 SQLite 数据卷和私密证书目录。公网运行需有效域名、证书、STUN/TURN 监听及独立转发端口范围。保存原有业务基线。已有生产反向代理、云安全组、全局包和开机配置属于单独审批范围。具体环境变量、命令、资源和回滚步骤见 [部署手册](../deploy/README.md)。
3. 发行时可将服务 HTTPS 地址预置到 APK，自托管通用包由手机主人首次指定一次地址。主人启用服务后手机自动建立设备身份并显示 8 位配对码。在同一网址输入完整配对码会绑定此浏览器并尝试连接在线手机。配对码有效 2 分钟，生成新码会作废旧码。每台设备对每个浏览器的授权自配对起有效 30 天。私密窗口结束、站点数据被清除或手机主人撤销授权后，当前浏览器需重新配对。
4. 手机使用 Android 私钥库保护设备令牌；手机授权后才访问共享目录。每次可选一个目录，更换后释放原授权。只收发所选目录的直接子文件，单次传一个文件，校验 SHA-256，重名会拒绝覆盖。移动浏览器存在临时存储时分块接收到该存储；不可用时内存接收上限为 64 MiB。会话中断须重新开始传输。
5. 正式升级保留正式签名及包名，并先备份本项目状态，验证授权、共享目录与本机停止操作。调试包用于隔离测试。卸载只针对确认属于本项目的包；先停止服务、撤销授权、恢复原输入法。服务端停运和数据卷清理应分别进行，按变更记录核实完成情况。

## 无人值守待机

首次在手机上配置可信的 HTTPS 服务并启用通知，在高级设置中完成一次 Root 检查。需要重启后也能上线时，勾选“开机时自动启用远控”。设置完成后退出高级设置、日志和系统授权页面。平时可以关闭 Activity，手机服务使用可见通知等待连接，收到已配对浏览器的请求后才唤醒屏幕和准备视频。浏览器断开后服务回到待机，手机端无需再点一次启用。

从 0.3.1 起，首次启用会记住“打开 App 时恢复待机”的意愿。普通进程退出后，重新打开被控端会自动启动服务。开机开关关闭时，重启后仍可通过打开 App 进入待机。App 明确收到停止指令或撤销浏览器授权后，单纯打开页面不会撤回这项决定。覆盖更新后，系统送达本包更新通知且当前运行意图仍启用时，服务会尝试自行恢复。系统“强行停止”后的恢复由用户明确打开或交互触发。[Android 包停止状态](https://developer.android.com/reference/android/content/pm/ApplicationInfo#FLAG_STOPPED)

“停止远控”会立即结束该次运行。若开机开关仍打开，下次系统开机广播到达时服务会再次启动。要长期停用，同步关闭开机开关。Android 或 MIUI 限制后台启动、冻结应用，或延迟开机广播时，手机端可能无法及时上线。手机高级设置提供通知、电池优化和应用详情入口。首次解锁前能否上线和能否取得可控画面是两个验收项。[Android 后台启动规则](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [30 分钟息屏验收流程](standby.md)

**在 Redmi 上允许其他 App 从后台调起被控端。** 首先在被控端授权外部 App 的包名及签名。然后从“高级设置 → 本应用系统设置”进入 MIUI 的单应用设置，允许被控端“自启动”。在被控端 0.3.1 的“高级设置 → 电池优化设置”中，按 Android 系统提示为被控端确认豁免。返回后核对“电池优化已豁免”。已豁免时再次点击可打开系统列表恢复优化。App 内的“开机时自动启用远控”单独决定系统开机广播到达时是否启用服务。

| 这台 Redmi Note 10 的系统设置（Android 13、MIUI 14） | 被控进程已退出时的结果 |
|---|---|
| 被控包的 MIUI 自启动关闭，默认电池优化 | 普通后台调用方的 `bindService()` 返回 false，被控端尚未收到请求。 |
| MIUI 自启动开启，默认电池优化 | 可见调用方能启动被控服务。普通后台调用方能绑定，但 Android 拒绝随后启动前台服务。 |
| MIUI 自启动开启，被控包获 Android 电池优化豁免 | 普通后台调用方成功冷启动，被控端上线，手机保持桌面。 |

绑定阶段即遭拒时，失败由调用方记录。若已绑定但 Android 拒绝启动前台服务，0.3.1 被控端日志可记录对应原因。尚无该豁免配置的待机耗电数据。启动用时与验收范围见[Redmi 真机记录](TEST-REPORT.md#031-启动与无界面调用)。

## 连接与故障定位

| 现象 | 核查方式 |
|---|---|
| 手机未显示配对码 | 核对手机上的 HTTPS 地址与证书、通知权限、远控启用状态及网络连通性。自托管时先升级协调服务，再使用新版手机端。 |
| 网页配对失败或显示设备忙 | 确认两端使用同一部署，使用手机上最新的完整 8 位码。码过期、已使用或已换码时重新取码。请求过于频繁时稍后再试。设备忙表示已有控制会话，先断开原会话即可。 |
| 在线但无法看到首帧 | 检查手机主人是否正在高级设置或系统授权界面，检查前台服务通知、Root 授权和屏幕捕获。系统录屏备用路径需要手机本次同意。 |
| 息屏连接失败 | 已配对的活动连接可触发短时唤醒；无密码且系统允许时使用 requestDismissKeyguard。wake_failed 表示系统未完成唤醒，wake_timeout 表示超过等待时间，local_unlock_required 表示需在本机解锁。重启未首次解锁时系统和私钥库能否就绪，应与日常无密码锁屏分别实测。 |
| 直连超时或转中继 | 从手机完成准备、双方开始 ICE 协商后计算首轮约 8 秒；该计时不含手机上线及唤醒。核对 WebRTC 统计中已选候选对的类型、网络接入和项目转发字节。relay_busy 表示唯一中继控制会话正在使用，relay_unavailable 表示服务未配可用中继。8 秒届满只说明该窗口内未建立连接。 |
| 持续低帧率、传文件时变慢 | 分开查看 RTT、实际码率、帧率、丢包与路径。中继健康默认 800 px、12 fps、600 kbps，滚动临时提升；拥塞时降到 640 px，8/6/4 fps。端点按目标视频码率和实测速率动态留出文件预算。全项目 4 Mbps 限额由容器网口整形执行。 |
| 应用状态显示未观察到 | 应用列表取自 PackageManager，进程状态来自系统可见的进程快照。unobserved 表示本次快照没有该包进程信息。普通关闭尝试移除可移除的任务；强制停止是独立操作。测试使用专用应用。 |
| 中文或触控异常 | 文本输入使用浏览器组合提交、Android 编辑器焦点和已选择的专用 IME。横竖屏切换会更新映射，切换期间请重新开始手势。旋转、多指、原生输入框、WebView 中文应分别覆盖。 |

实测时分别记“直连成功次数/该组合有效尝试数”“中继成功数/实际兜底尝试数”和“最终可操作数/所有尝试数”，公布超时及离线个案。操作延迟从浏览器输入计到相应画面到达，网络 RTT 单列。项目流量、内存和限额验证参考部署手册；实测报告给出本次实际覆盖面。

## 外部 APP 接口

外部包名和签名由手机主人事先授权。Android 侧绑定显式组件 dev.lowlatency.remote/dev.lowlatency.remote.ApiService。AIDL 包为 dev.lowlatency.remote，接口名 IRemoteControl。另一工程复制 AIDL 定义，在应用清单的 queries 中声明 dev.lowlatency.remote，再显式绑定。解绑仅释放调用方的 Binder 连接。[AIDL 定义](../android/app/src/main/aidl/dev/lowlatency/remote/IRemoteControl.aidl)

对自动化 App，可在已经运行的 Activity 或 Service 中调用 `RemoteStarter.startAndAwaitReady(context, 30_000L, callback)`。它使用 Android 服务接口，全程不创建被控端 Activity。回调 `READY` 表示服务空闲、已接通信令且本机授权界面未阻挡。调用方应在该状态之后连接网页；已有会话会收到 `BUSY`。系统拒绝绑定会立即收到 `BIND_REJECTED`。后台冷启动失败时不能据此承诺设备已经上线。样例保留有界等待、一次启动请求和解绑处理。[无界面调用实现](../android/sample/src/main/java/dev/lowlatency/sample/RemoteStarter.java) · [接入示例](../android/README.md#外部接口)

| 调用 | 语义及结果 |
|---|---|
| start() | 手机主人已完成首次启用并允许通知时，向 Android 请求启动前台服务。该调用返回后可查询服务与协调连接的异步状态。 |
| stop() | 停止当前运行并结束现存会话。设备下次重启是否启用由手机主人设置的独立开机开关决定。 |
| getStatus() | 返回 UTF-8 JSON。version 当前为 1。enabled 是本次运行意图，autoStartOnBoot 是下次开机策略，running 是服务正在运行，coordinatorConnected 是信令已接通。readyForConnection 表示服务空闲、信令可用且本机授权界面未阻挡连接。sessionActive 表示已接受控制请求，首帧和实际操作回显需由浏览器确认。lastError 是最近的设备侧信息。 |

安装调用方后，在被控端输入其准确包名，核对当前证书 SHA-256 并授权。每次 Binder 调用均校验调用者 UID 的唯一包和当前签名。未授权、签名改变或共享 UID 调用会抛出 SecurityException。调用方需要分别处理绑定失败及获准绑定后启动前台服务失败，并等待就绪状态。示例提供这两类错误与就绪回调。Redmi 所需设置和三组对照结果见本页[无人值守待机](#无人值守待机)。

```java
Intent service = new Intent().setComponent(new ComponentName(
    "dev.lowlatency.remote", "dev.lowlatency.remote.ApiService"));
// ServiceConnection.onServiceConnected 收到 binder 后执行。
IRemoteControl remote = IRemoteControl.Stub.asInterface(binder);
remote.start();
JSONObject status = new JSONObject(remote.getStatus());
boolean coordinatorConnected = status.getBoolean("coordinatorConnected");
// 显式停止仅在调用方实际希望关闭远控时执行。
```
