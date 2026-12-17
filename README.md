# Android 自动化与远程控制

**让手机按计划执行任务，在浏览器看结果，需要时再接手。** 这套自托管工具把手机上的自动化流程和浏览器里的实时远控放在一起。你可以从电脑或另一部手机管理家里的备用机、办公室的测试机。

[English](README.en.md) · [部署服务](deploy/README.md) · [下载 Android 调试包](android/dist/app-debug.apk?raw=true) · [配置手机](android/README.md#初次使用) · [编写自己的流程](docs/AUTOMATION.md#新增一个-java-模块)

比如，让测试机每天 9 点自动验证点击、拖动和中文输入，成功后再检查屏幕采集。**运行时可以关掉浏览器**，稍后打开「活动日志」看执行结果和耗时。哪一步出了问题，就打开那次运行的日志，或连上手机查看现场。

![网页控制台示例，左侧是两台手机的连接状态、最近电量和唤醒入口，右侧是每日定时和跟随流程的运行结果](docs/images/web-console.png)

*控制台使用示例数据。点击「查看日志」可以展开当次运行的步骤和流程提交的截图。*

## 你可以怎么用

| 想做的事 | 从哪里操作 |
| --- | --- |
| 让手机自己执行重复任务 | 在手机上给流程添加计划。可以开机后固定或随机延时、每天定时，或跟随另一个计划的执行结果。 |
| 临时跑一次，看看进度 | 在已配对的网页点「自动化流程与记录」。不用先连接视频，就能启动流程、撤回手机尚未接收的请求或停止运行。 |
| 查看多台设备 | 在同一浏览器查看已配对设备的状态、最近上报的电量和运行记录。手机离线时仍可查看已经上传的报告。 |
| 临时操作手机或取文件 | 在 Chrome 中点选可连接的设备，查看实时画面、点按、滑动、输入中文，或收发授权目录中的文件。流程还在操作时，建议先点「停止自动化」再接手。 |

## 用手机浏览器远程操作

看到「画面和控制已连接」后，直接在画面上点按、滑动或双指缩放。点左图黄圈里的 **「工具」悬浮按钮**，即可展开右图的控制面板。按钮挡住内容时，按住它上下拖动，或拖到屏幕另一侧。

![同一次远控连接的两个状态。左图标出屏幕右侧的「工具」悬浮按钮，右图展开控制面板，显示自动化入口、系统按键、文字输入、画质、应用和文件管理。](docs/images/mobile-remote-tools.png)

可以在面板里切换应用、发送中文、传输文件或查看自动化记录。画质默认随网络自动调整。需要手动设定或恢复自动画质时，展开「高级设置」。点「收起」回到远控画面，连接会保留。结束会话时点「断开」。

*控制界面截自本地 WebRTC 会话，手机桌面为模拟画面。*

## 开始前先确认

- **手机和权限**　准备一台自己有权管理的 Android 手机。自动化采屏和触控需要 Root。人工远控可用系统录屏许可作为备用画面来源。安全锁屏需要机主解锁。
- **服务和浏览器**　你需要自行部署协调服务，提供手机和浏览器都能访问的 HTTPS 和 WSS。网页由 Go 服务直接提供，控制端用 Chrome 即可。
- **现成流程与扩展**　公开调试包提供三个可运行的示例。你可以直接为它们安排执行时间。要让手机自动操作其他应用，需要用 Java 编写流程并重新构建 APK。

## 首次使用

1. **部署服务。** 按[部署说明](deploy/README.md)准备 HTTPS 入口和 WebRTC 连接。只有公网 TCP 443 可用时，参考[单端口方案](deploy/README.md#只有公网-tcp-443-时)。只想先看网页，可从下方本地预览开始。
2. **启用手机端。** 安装 [arm64 调试 APK](android/dist/app-debug.apk?raw=true)，点「启用远控」，填写服务的 HTTPS 根地址，允许通知并在高级设置完成 Root 授权。需要中文输入或传文件时，再配置[文字辅助和共享目录](android/README.md#初次使用)。
3. **配对浏览器。** 在 Chrome 打开控制台。启用密码登录时，网页地址为服务根地址加 `/new_rc`。输入手机显示的 8 位配对码，保留开头的零。配对码两分钟内有效，只能用一次。机主可以随时撤销配对。
4. **验证连接。** 在手机上选择「高级设置 → 打开本机测试画面」，然后在网页选择这台设备，验证点击和滑动。连接失败时，按[设备上线、首帧和操作回显](docs/OPERATIONS.md#连接与故障定位)逐项排查。

<details>
<summary>只想先预览网页？在 Linux x86_64 上本地启动</summary>

首次使用可直接克隆仓库并运行预览脚本。已有本地副本时，在仓库根目录执行最后一行即可。

```bash
git clone https://github.com/sidazhang123/Android-Automation-and-Remote-Control.git
cd Android-Automation-and-Remote-Control
bash deploy/loopback-test.sh 18787
```

在同机浏览器打开 [http://127.0.0.1:18787/](http://127.0.0.1:18787/)。首次打开时设备列表为空。脚本只监听本机，按 Ctrl+C 退出。正式连接手机需要受信任的 HTTPS 服务。[回环测试说明](deploy/README.md#无-docker-回环测试)

</details>

## 试运行自动化

先断开人工控制会话。打开手机端的「自动化流程」，勾选「启用自动化」，再点「屏幕采集自检 → 立即运行」。在网页「活动日志」里点开这次记录，查看手机报告的画面尺寸。自动化默认关闭，打开后，已配对的浏览器也能启动手机中的流程。

| 公开版自带流程 | 验证内容 |
| --- | --- |
| [屏幕采集自检](android/app/src/main/java/dev/lowlatency/remote/workflows/FrameCheckWorkflow.java) | 取一帧并报告图像尺寸，不触摸屏幕，也不上传图片。 |
| [本机交互测试](android/app/src/main/java/dev/lowlatency/remote/workflows/DemoWorkflow.java) | 打开应用自带的测试画面，点击、拖动、输入中文，核对结果并提交测试区域截图。 |
| [流程编写示例](android/app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java) | 演示等待界面、并行检查文字与颜色、处理超时和提交结果图。适合用作新流程的起点。 |

**复现上图的两步计划**

1. 配好中文输入辅助。在「本机交互测试」下点「新增计划」，选择「每天定时」，设为 09:00 或下一个方便观察的时刻。
2. 在「屏幕采集自检」下新增「跟随其他流程」计划，选择「本机交互测试」，设置成功后间隔 0 分钟。
3. 保存并离开管理页。到期后在网页「活动日志」查看两条记录。手动点「立即运行」只运行当前流程，验证跟随关系要等计划触发。

## 关闭网页后会怎样

**计划在手机上执行。** 关闭浏览器或暂时断网，手机仍可调度已保存的计划。依赖网络的步骤仍可能失败，未上传的结果会在恢复通信后尝试补发。手机端点「停止远控」会取消运行和排队，保留计划配置。

**待机时可能有延迟。** 断开远控后有 5 分钟快速重连窗口。进入深度待机后，手机以约 10 分钟为目标间隔检查唤醒和任务请求。定时任务可能延后，超过 30 分钟启动宽限会跳过。想临时连入时，可在网页登记唤醒并开启上线通知。[待机与唤醒](web/README.md#长待机与上线提醒) · [计划规则](docs/AUTOMATION.md#三种计划共用一个队列)

**视频和报告走不同的路径。** 实时画面、输入和文件通过 WebRTC 传输，默认先直连，失败后尝试中继。每台手机同时接受一个人工控制会话。协调服务接收运行日志和流程主动提交的图片，网页可查最近 72 小时内的报告。容量不足时旧记录可能提前清理。[图文报告和权限](docs/AUTOMATION.md#图文报告和权限)

## 接入自己的流程

从 [WorkflowDemo.java](android/app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java) 复制流程结构，实现 [AutomationModule](android/app/src/main/java/dev/lowlatency/remote/engine/AutomationModule.java)，在[注册表](android/app/src/main/java/dev/lowlatency/remote/automation/AutomationRegistry.java)加入实例，然后[重新构建并签名](android/README.md#windows-构建)。网页只能启动已经编入手机端的模块，计划仍在手机上编辑。

- **定位目标**　用[取色、透明模板和文字轮廓匹配](docs/IMAGE-MATCHING.md)找到按钮或文字。背景变化但图标固定时，可以只比较模板中不透明或半透明的像素。
- **执行和验收**　通过[执行上下文](android/app/src/main/java/dev/lowlatency/remote/engine/AutomationContext.java)输入手势、等待画面变化、核对结果，按需提交进度和局部截图。[完整开发指南](docs/AUTOMATION.md)
- **对接其他 Android 应用**　经机主授权包名与签名后，可通过 AIDL 查询状态、启停远控。[接口说明](android/README.md#外部接口) · [独立示例 APK](android/dist/sample-debug.apk?raw=true)

## 项目与验证范围

公开调试包为 **0.4.9，arm64-v8a**。主要实测设备为 Redmi Note 10，Android 13、MIUI 14、Magisk Root。其他机型的开机自启、后台运行和省电策略需实机确认。调试包供测试使用，长期部署请自行构建并保管签名密钥。

[手机端代码结构](android/README.md#代码结构) · [浏览器控制台](web/README.md) · [Go 协调服务](server/) · [通信协议](PROTOCOL.md) · [设计与选型](docs/RESEARCH.md)

[使用与运维](docs/OPERATIONS.md) · [无人值守待机](docs/standby.md) · [公网连接验证](docs/redmi-marker.md#两部手机手测公网直连) · [实测报告](docs/TEST-REPORT.md) · [部署与回滚](docs/ENVIRONMENT-REPORT.md)
