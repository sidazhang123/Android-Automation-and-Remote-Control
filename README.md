# Android Web Remote Control

在电脑或手机的 Chrome 中，用一次性配对码连接自己的 Android 手机。你可以查看实时画面、点按和滑动、输入中文、传输共享目录中的文件，也可以在手机上安排自动化流程，在网页查看运行记录。

[下载被控端调试 APK](android/dist/app-debug.apk) · [部署服务](deploy/README.md) · [Android 构建与签名](android/README.md) · [编写自动化流程](docs/AUTOMATION.md)

## 首次使用

1. **部署协调服务。** [Go 服务](server/)从 [web/](web/) 直接提供控制台，前端无需单独构建。准备手机和浏览器都能访问的 HTTPS 入口、WSS 及受限的 STUN/TURN 服务。启用密码登录时，浏览器访问 `/new_rc`，手机填写同一站点的 HTTPS 根地址。
2. **启用手机端。** 安装被控端，填写服务地址并允许前台通知。在高级设置里完成 Root 授权。中文输入辅助和共享目录按需开启。[首次配置](android/README.md#初次使用)
3. **在浏览器配对。** 输入手机首页的 8 位数字，保留开头的零。配对码两分钟内有效，只能用一次。同一浏览器配置文件可记住配对 30 天。手机端可随时停止服务或撤销授权。
4. **检查画面和操作。** 网页默认先尝试 WebRTC 直连，失败后申请中继。可开启「直接使用中继」跳过直连等待。看到首帧后，点按手机端的本机测试画面，确认操作回显。设备上线、建立连接、显示首帧和输入生效可分别排查。[连接与故障定位](docs/OPERATIONS.md#连接与故障定位)

只想先查看配对页时，可在 Linux x86_64 上从仓库根目录执行 `bash deploy/loopback-test.sh 18787`，在同机浏览器打开 [本地控制台](http://127.0.0.1:18787/)。手机正式连接需要受信任的 HTTPS 服务。

## 三端如何配合

| 组件 | 职责 |
| --- | --- |
| [Android 被控端](android/) | 管理设备身份、本机授权和待机，采集屏幕并执行输入。在手机上保存计划、调度流程和生成报告。 |
| [浏览器控制台](web/README.md) | 配对和选择设备，接收视频、发送控制指令，查看网络路径、运行进度与活动日志。 |
| [Go 协调服务](server/) | 提供网页、配对、信令、唤醒请求和报告同步。直连时视频与控制数据由两端通过 WebRTC 传输，需中继时使用 [coturn](deploy/coturn.conf)。 |
| [独立调用示例](android/sample/) | 演示另一个 Android App 经包名与签名授权后，通过 AIDL 启动、停止远控或查询状态。[示例 APK](android/dist/sample-debug.apk) · [接口说明](android/README.md#外部接口) |

一台手机同时只接受一个人工控制会话。断开后立即释放远控的采集订阅和编码，保留 5 分钟快速重连窗口。长期待机时，系统闹钟按 10 分钟目标间隔检查唤醒请求。实际唤醒时间受系统省电策略影响。[待机与上线提醒](docs/standby.md)

## 试运行自动化

自动化默认关闭。在手机首页打开「自动化流程」并启用，先用「屏幕采集自检」确认 Root 镜像可用。需要测试点击、拖动和中文输入时，配置好输入辅助，再运行「本机交互测试」或「流程编写示例」。流程运行前请离开管理页面。

- **手机端**可配置开机随机区间、每日时间和跟随计划。已保存的本机计划可离线调度。
- **已配对网页**可从「自动化流程与记录」运行或停止流程，在「活动日志」查看已上报的文字与图片。服务仅保存流程主动提交的图片，图文最长保留 72 小时。
- **开发者**从 [工作流示例](android/app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java) 开始，在 [注册表](android/app/src/main/java/dev/lowlatency/remote/automation/AutomationRegistry.java) 添加实例后重新构建。流程使用 [执行上下文](android/app/src/main/java/dev/lowlatency/remote/engine/AutomationContext.java) 访问屏幕、图检和任务工具。[新增模块](docs/AUTOMATION.md#新增一个-java-模块) · [图像匹配](docs/IMAGE-MATCHING.md)

Android 源码按职责拆为 [引擎](android/app/src/main/java/dev/lowlatency/remote/engine/)、[流程调度与管理](android/app/src/main/java/dev/lowlatency/remote/automation/)、[具体流程](android/app/src/main/java/dev/lowlatency/remote/workflows/)、[远控](android/app/src/main/java/dev/lowlatency/remote/control/)、[设备操作](android/app/src/main/java/dev/lowlatency/remote/device/) 和 [公用工具](android/app/src/main/java/dev/lowlatency/remote/common/)。各包入口与调用关系见 [Android 代码结构](android/README.md#代码结构)。

## 设备与验证范围

主要验证设备为 Redmi Note 10，系统为 Android 13、MIUI 14，使用 Magisk Root。系统录屏许可可作为人工远控的备用采集方式，自动化需要 Root 镜像。遇到安全锁屏时需要在手机上解锁。开机自启、后台运行和电池优化设置见[无人值守待机](docs/OPERATIONS.md#无人值守待机)。

公网验收需要两端使用独立互联网接入，分别记录直连和中继的路径、静止首帧、输入回显与恢复情况。局域网、共用热点和回环测试仅用于开发回归。双手机蜂窝测试与电脑经另一部手机热点控制的结果分开记录。[双手机直连诊断](docs/redmi-marker.md#两部手机手测公网直连) · [实测报告](docs/TEST-REPORT.md)

本项目的公网部署预算为总出口最高 4 Mbps，服务组峰值内存最多 500,000,000 字节。中继默认长边 800 px、12 fps、600 kbps。文件传输使用剩余预算，拥塞时暂停。

[通信协议](PROTOCOL.md) · [设计与选型](docs/RESEARCH.md) · [使用与运维手册](docs/OPERATIONS.md) · [环境变更与回滚](docs/ENVIRONMENT-REPORT.md)
