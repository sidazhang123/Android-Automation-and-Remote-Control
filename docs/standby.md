# 30 分钟息屏待机验收

验收对象是已启用的 Redmi 被控端。默认观察 30 分钟，结束后由 Windows Chrome 发起一次连接。结果分为三项：协调服务在采样时是否认为手机在线、主控是否收到实际呈现的视频帧、手机是否通过控制通道返回与该次命令匹配的确认。已有的短时息屏测试、单点内存快照及本地合成回归见[实测报告](TEST-REPORT.md)。本程序本身不能据此证明 MIUI 已进入深度 Doze 或通过 72 小时待机。

公网待机验收要求观察机和手机在开始与末次唤醒时均有可核对的独立互联网接入。记录中途网络变化，并在末次连接传输画面、收到控制回复时核对实际媒体候选对。分别记录这一轮走公网直连还是公网 TURN。使用被控手机热点、USB 网络转发或同一局域网的结果计入相应环境的功能回归。此前的 30 分钟热点试次归入此类。[公网路径取证](redmi-marker.md#公网端到端试次)

## 五分钟快速重连与长待机

0.3.13 在断开后保留 5 分钟的快速重连窗口，然后停止信令和前台服务。长待机仅向 Android 的 AlarmManager 登记下一次唤醒检查。目标间隔为 10 分钟，有精确闹钟资格时使用 `setExactAndAllowWhileIdle`。MIUI 即使授予了精确闹钟权限，也可能提前或延后投递。被控端用本轮闹钟的标识核对回调，提前到达的有效检查仍会执行并安排下一轮。应用内的“长待机”描述的是本应用关闭主动工作后的状态，系统是否实际挂起以及累计挂起时长需从电源记录核对。

网页可给离线的已配对设备登记一次有效期最长 30 分钟的请求，也可取消。手机只在检查到有效请求时重新连接信令，并给用户 5 分钟返回窗口。点设备连接时才亮屏、准备采集。iPhone 用户需通过 Chrome 分享菜单添加到主屏幕，再从主屏幕图标打开并开启“上线通知”（iOS 16.4 及以上）。iPhone 走 Apple Web Push，Android Chrome 走 FCM。即使关闭控制页仍有机会收到通知，点击后回到控制台。通知可达性取决于 Chrome、系统通知权限以及推送服务网络。

真机功能回归使用 `tests/redmi_disconnect.py`。在手机打开项目高级设置或测试页，并使用仅配对此测试设备的浏览器。脚本通过公网 TURN/TLS 检查首帧和控制确认，分别核对窗口内重连、跨过旧截止时刻仍可操作、再次断开后信令离线、登记请求后重新上线和首帧。USB 用于核对屏幕和锁屏状态。测自然 suspend 需另做断电、断 USB 试次。

## 使用前准备

1. 使用获准测试的手机，关闭其他控制网页和远控会话，暂时停用会主动操作它的外部测试程序。将手机留在专门的测试画面，避免控制网页无意显示私人内容。网页需要当前服务的可信入口；外部使用 HTTPS，回环 HTTP 可用于隔离联调。
2. 记录起始时间、机型/系统构建、应用版本、网络（例如独立 Wi-Fi 或手机热点）、供电、USB 数据连接、充电和屏幕状态、MIUI 电量策略及是否需要解锁。若准备走自然深度休眠，手机应脱离电源、静置息屏，观察机依靠独立网络。若调试链路必须保留 USB、供电或手机热点，应照实记录，仍可验证这种条件下的 30 分钟息屏可达性。
3. Windows 安装桌面 Chrome、Python 3.10+ 和项目验收所用 Playwright Python 包。从工程根目录运行。测试用浏览器的既有 Playwright storage_state 文件属于私密凭据，保存在工程发布目录外；程序只取目标入口所需的配对 Cookie；使用 /new_rc/ 时也读取该路径的登录 Cookie。已授权多台设备时传入准确的 --device-id。不带 --storage-state 时，在终端隐藏输入本机新生成的 8 位配对码，HTTP 兑换本身不会拉起控制会话。该流程需在配对码有效期内完成。

```powershell
py -3 tests/standby.py observe --origin https://your-test-host.example --storage-state C:\rtc-private\owner-state.json --minutes 30 --interval 60 --power unplugged --usb detached --output C:\rtc-results\standby-30m.jsonl
```

程序先核对目标已授权且可查询，再在终端等候确认。此时结束本机设置、息屏、静置，输入 START 开始。已由现场人员完成这些操作的非交互运行可传 --screen-off-confirmed。有 USB 数据连接并从 USB 供电的测试使用 --power usb-powered --usb data。输出目录须已存在，结果文件须为新文件。默认末次检查和连接总时限为 900 秒，可用 --deadline 调整；在报告中保留实际参数。

## 检查行为与判读

| 阶段 | 如何观测 | 如何判读 |
|---|---|---|
| 开始和待机 | 空 Chrome 上下文只定期读取协调服务器缓存的 /api/devices。期间不打开控制网页、不创建 WebRTC、不连 ADB、不点亮屏幕，也不改变产品本身的心跳机制。 | standby_start 与 standby_end 界定实际时段。online_at_all_samples 表示每次有效读数均在线；采样间隙内仍可能出现短断。长待机期间 offline 属预期，须结合末次登记、上线和控制结果判断。认证失效、API 错误、观察机休眠造成的大间隔或报告中途结束均须标注。 |
| 末次唤醒 | 待机结束后加载真实网页，设备离线时先登记唤醒，设备上线后再点击连接。浏览器 requestVideoFrameCallback 记录呈现时刻，同时核对解码帧数和实际 ICE 路径。 | first_frame_ms 从网页实际触发连接的点击计时。attempt_wall_s 还包含加载页面、等待设备可选和动作调度。connect_messages 大于 1 表明产品重试过；没有点击/没有首帧、路径未知分别报告。 |
| 控制确认 | 收到首帧后，在正常控制数据通道上重发既有画质参数并附唯一 ID，验证手机返回成功且 ID 相同。最后主动断开。 | frame_and_control_ack 证明首帧及控制往返。first_frame_only 不能证明可操作。该测试不读视频像素、不注入屏幕坐标、不持久化画面。若要验证“点击后对应画面变化”，另在专用测试 Activity 使用[编号回显验收](redmi-marker.md)。 |

30 分钟结论必须结合实际观察时长、每次在线状态、末次唤醒结果与现场条件。该脚本只写时间、状态和统计值，不写配对码、设备 ID、候选地址或屏幕内容。中间若有人操作手机、来电点亮屏幕、改变供电/网络，须补记时间和原因，将本次列为受到干扰。若无法独立证实系统进入深度 Doze，报告填写“未验证”。不要在自然待机期间反复查询手机电池、屏幕或进程状态，不要强制进入 idle 模拟自然休眠。

Android 的 Doze 会在符合条件时推迟后台网络与 CPU 活动；不接电、静置、息屏是相关条件。前台服务受系统启动限制，在 Android 13 的“受限”电池状态下开机广播也可能被推迟。Direct Boot 支持首次解锁前的设备加密存储，凭据加密区则要等首次解锁。普通息屏、开机后尚未首次解锁、已启用安全凭据的锁屏应分别记结果。重启另按测试环境授权要求实施。[Doze 与 App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby) · [Android 13 受限电池行为](https://developer.android.com/about/versions/13/behavior-changes-13#battery-resource-utilization) · [前台服务后台启动规则](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [Direct Boot](https://developer.android.com/privacy-and-security/direct-boot)

## 可选的更长覆盖和电耗对照

- 如需延长待机验证，使用 --minutes 4320、--interval 300 观察 72 小时，只在最后主动连接。观察机保持运行，网络不依赖被测手机提供热点。实际时长不足、服务端采样缺失、未完成末次唤醒的结果保留为未完成。若要分别测 2、8、24、72 小时后的唤醒，安排独立试次，避免中间主动唤醒改变后续条件。
- 30 分钟整数电量变化只作现场记录。需要测额外耗电时，在同一手机上分开进行两轮匹配的 8 小时自然息屏，分别关闭与启用远控，起止时读电量百分比。两轮均不充电，保持网络、信号环境、系统电量策略、使用条件、起始电量和大致温度相近。电耗试次的末次电量应在建立远控或重新接 USB 之前读取。记录读数来源、读数时间、中途唤屏与外部扰动。整数电量和单组对照的误差较大，必要时交换顺序并重复。
- 可离线计算两轮原始掉电，参数依次为开始百分比、结束百分比、实际小时数。同机同条件由操作者确认。程序仅对两轮均为 8–8.25 小时的匹配数据输出额外百分点，不将短时变化外推成 8 小时结果。

```powershell
py -3 tests/standby.py battery --baseline 80 77 8.0 --enabled 80 75 8.03 --matched-conditions
```

## 验证观测程序

```powershell
py -3 tests/standby_test.py
py -3 tests/standby_test.py --server C:\rtc-build\rc-signaling-windows.exe
```

第一条检查在线、离线、未知、间断、首帧、控制确认及电耗判定。第二条使用临时数据库、本机回环 Go 服务、Chrome 和已有合成视频夹具，真实跑约 4 秒钟的观察与一次终端连接，验证待机结束前没有发出设备会话消息。该合成结果只验证程序和本机链路。
