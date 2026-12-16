# 手机自动化流程 · 0.4.9

流程随 Android App 编译，**手机决定启停、计划和执行**。网页可以手动启动内置流程、撤回未领取请求、停止当前流程和查看报告。协调服务只保存设备目录、待领命令和近期图文。设备断网仍能执行已有的本机计划。

## 先试一次

1. 更新[协调服务、网页及反向代理](../deploy/README.md)，再安装 [Android APK](../android/dist/app-debug.apk)。在手机上启用远控，允许通知，完成 Root 授权和[中文输入辅助配置](../android/README.md#初次使用)，用浏览器配对。
2. 断开人工会话，在手机首页打开「自动化流程」，勾选「启用自动化」。默认关闭。开启后，持有本机有效配对授权的浏览器可手动运行目录中的任一流程。单个计划停用只影响计划触发。
3. 点「流程编写示例 → 立即运行」。流程打开本机测试页，点击计数、拖动滑块、输入中文，并行核对结果条上的底色、成功文案和前后画面变化。通过后只提交结果条。原「本机交互测试」和仅读取一帧的「屏幕采集自检」仍可单独运行。
4. 在网页点击设备下方的「自动化流程与记录」，选择一次运行查看文字和可放大的图片。「活动日志」也会合并已配对设备的近期结果。手机离线时仍可查看已上传内容。远控中也可从工具面板进入，视频上的「停止自动化」只停止该次运行。
5. 验证跟随时，给交互测试新增一个即将到来的每日计划，再给屏幕采集自检新增「跟随」计划，选择交互测试成功后 0 分钟。离开管理页等待。**手机或网页点立即运行只执行单个流程**，不会带出后继。

## 三种计划共用一个队列

同一模块可以保存多条独立计划。开机计划另需打开「开机时自动启用远控」。修改设置、保存计划与查看历史无需建立控制会话。

| 触发方式 | 到期时刻 | 等待时的电源策略 |
| --- | --- | --- |
| 开机自启后 X～Y 分钟 | 0 ≤ X ≤ Y ≤ 30，输入整数分钟。以本次开机自动启用远控的请求时刻为零点，在含两端的 [60X, 60Y] 整秒中均匀抽取一次。X = Y 为固定延时 | 保持信令和 CPU 到最后一个未来目标，允许熄屏。以单调时钟计时，独立的系统闹钟兜底 |
| 每天 HH:mm | 手机本地时区，每个计划每天至多一次，首次启用从下一次目标开始 | 活跃时进程内检查，深度睡眠时搭乘下一次待机检查 |
| 跟随某个模块 | 前序的计划实例成功后触发，可选失败也触发。延迟从结束时刻算起，0 分钟立即入队 | 有延迟时允许深度睡眠，到期后随常规检查领取 |

- 每次开机的抽样在手机持久化。重复广播、进程重建、修改区间均不重抽。新增或修改的开机时间下次开机生效。停用、删除会撤销该计划当前的等待和运行。新开机会清除旧的开机与跟随预约。
- 支持「仅在每天首次开机时运行」的模块可按计划单独勾选，默认关闭。按手机本地日期记录开机自启时间，当天再次重启时勾选的计划不抽样、不排队。首次任务尚未执行或执行失败也不补跑，午夜过后首次开机恢复。
- 跟随以模块为前序，任一计划实例满足条件即可。禁止自引用和间接成环。取消、跳过、中断不触发后继。修改既有延时不重写已生成的预约。
- 同一时刻最多 1 个运行、99 个等待。到期的开机任务排在其他待办之前，同级按到期先后，不抢占已启动的流程。超出容量或错过 30 分钟可启动期会跳过。网页请求从提交时开始计时，领取不会续期。每次执行另有 30 分钟超时，模块应响应中断。
- 进程重建将已领取的运行记作「已中断」，不会重复执行。停止远控会停下当前流程、取消预约并保留计划和自动化开关。关闭自动化保留远控。计划和最近 32 条状态保存在设备加密存储。
- 精确指到期调度。设备尚未首次解锁、有凭据锁屏、正在配置本机权限或有前序占用时，实际输入可能延后。执行中失去授权会停止操作。系统拒绝后台启动、回收进程或撤销精确闹钟权限可能影响到达时间。Android 12 及以上可从管理页查看缺失授权并打开系统设置。

## 活跃待机和深度睡眠

「活跃待机」保持 WSS，网络正常时可立即发起连接。开机、人工唤醒和远控断开有原有的 5 分钟窗口。流程运行和领取命令也会短暂保持服务。**自动化结束不会重置这 5 分钟**。深度睡眠指本应用关闭前台服务与 WSS，系统按目标 10 分钟一次交付待机检查，实际间隔可变。系统是否进入 Doze 需另外实测。

```mermaid
flowchart LR
  A["活跃待机<br/>可连接，允许息屏"] -->|人工连接| R["人工远控"]
  R -->|断开，保留 5 分钟| A
  A -->|有可执行任务| F["执行流程<br/>仍可人工连接"]
  R -->|流程到期| B["人工远控与流程并行"]
  B -->|流程结束| R
  B -->|远控断开| F
  F -->|结束，仍有窗口或未来开机目标| A
  A -->|窗口结束且无其他在线需求| S["深度睡眠<br/>待机可唤醒"]
  F -->|结束，无其他在线需求| S
  S -->|约 10 分钟| C{"检查"}
  C -->|无到期任务和请求| S
  C -->|仅到期任务或网页流程| F
  C -->|普通唤醒，可同时领取流程| A
```

下图每行独立，时间向右。A 表示活跃待机，S 表示深度睡眠，F 表示执行流程，R 表示人工远控，检查时刻仅为示例。普通检查保持息屏，实际运行流程时才准备屏幕。

```text
普通开机      0 A ─────────── 5 S ─────── 15 检查 ── S
早于窗口      0 A ── 2 F ── 3 A ── 5 S
随机晚于窗口  0 A ── 5 A ───────── 9:37 F ── 结束 S
两个开机任务  0 A ── 4 F ── 6 A ───────── 18 F ── 结束 S
每日计划      08:00 S ── 08:06 到期 ── 08:10 检查 F ── S
延迟跟随      F₁ 结束 S ── +3 到期 ── +10 检查 F₂ ── S
网页发起      S ── 提交 ── 下次检查 F ── 结束 S
人工并行      R ── R+F ── F 结束 R ── 断开 A ── +5 S
```

若普通唤醒和自动化同时到达，保留普通唤醒窗口。若安全锁屏挡住已到期任务，只有其他在线需求才继续保活。解锁后在下次可用检查时再尝试。只有流程本身唤亮的屏幕才尝试归还，人工会话和本机授权页面优先。

## 新增一个 Java 模块

在 [workflows 目录](../android/app/src/main/java/dev/lowlatency/remote/workflows/) 新建类，实现 [AutomationModule](../android/app/src/main/java/dev/lowlatency/remote/engine/AutomationModule.java)，在 [AutomationRegistry](../android/app/src/main/java/dev/lowlatency/remote/automation/AutomationRegistry.java) 中导入新类并在列表中加入实例，重新构建 APK。标识须唯一且跨版本稳定，使用 1～96 个英文字母、数字、点、下划线或短横线。最多 64 个模块。名称、说明的 UTF-8 编码分别不超过 128 和 512 字节。实例复用，每次运行的变量留在方法内。

```java
package dev.lowlatency.remote.workflows;

import dev.lowlatency.remote.engine.AutomationContext;
import dev.lowlatency.remote.engine.AutomationModule;
import dev.lowlatency.remote.engine.AutomationResult;

import android.graphics.Bitmap;

/** 只报告测试页色块是否匹配，不提交屏幕。 */
public final class ColorCheck implements AutomationModule {
    public String id() { return "color-check"; }
    public String name() { return "颜色自检"; }
    public String description() { return "检查预先打开的测试页中心是否为指定颜色"; }

    /** 一次采集只在本次调用内使用。 */
    public AutomationResult run(AutomationContext ctx) throws Exception {
        ctx.report("正在检查中心色块", 30);
        Bitmap frame = ctx.screen().capture();
        try {
            if (!ctx.vision().matchesColor(frame, 0.5, 0.5, 0x118866, 20))
                return AutomationResult.failure("中心色块未匹配");
            return AutomationResult.success();
        } finally {
            frame.recycle();
        }
    }
}
```

建议从带步骤注释的 [WorkflowDemo.java](../android/app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java) 复制模块骨架。保留总预算、取消检查和位图回收，把打开本机测试页、读取控件和画出成功文案的部分换成实际业务的定位与模板。也可以参考更短的[本机交互测试](../android/app/src/main/java/dev/lowlatency/remote/workflows/DemoWorkflow.java) 和 [屏幕采集自检](../android/app/src/main/java/dev/lowlatency/remote/workflows/FrameCheckWorkflow.java)。

| 公共入口 | 使用约定 |
| --- | --- |
| `ctx.check()`、`ctx.waitFor(ms)` | 长循环主动检查取消，等待可中断。让中断向外传播，禁止在运行结束后保留控制器或启动游离线程 |
| `ctx.tasks()` | 当前运行独享的 [WorkflowTasks](../android/app/src/main/java/dev/lowlatency/remote/engine/WorkflowTasks.java)，提供计时、条件等待、异步、并行和直接子进程管理 |
| `ctx.screen()`、`ctx.input()` | 同一个 [ScreenController](../android/app/src/main/java/dev/lowlatency/remote/device/ScreenController.java)。支持 tap、longPress、drag、swipe、gesture、text、key、apps、launch、closeApp |
| `screen.reference(w,h)` | 默认以当前方向左上角为原点，坐标 0～1。参考图坐标按末像素 w−1、h−1 换算。多点手势每行是 [x1,y1,x2,y2] |
| `screen.capture()`、`screen.capture(rect)`、`ctx.template(R.raw.name)` | 获取整帧、截图像素矩形或原像素模板。模板放在 res/raw。矩形不含右、下边界。调用者负责 recycle |
| `ctx.vision()` | [ImageInspector](../android/app/src/main/java/dev/lowlatency/remote/device/ImageInspector.java) 提供取色、颜色容差、逐像素模板匹配和区域变化检测。findTemplate 未命中返回 null，waitForColor、waitForTemplate、waitUntilGone、waitForChange 超时抛 TimeoutException |
| `ctx.vision().matchesSimilar(frame, template, rect)`、`waitForSimilar(template, rect, timeoutMs)` | 对比单个文字块或图标，支持轻度字号变化、缩放及 JPEG 压缩。前者返回布尔值，后者复用模板特征并在超时后抛出 TimeoutException。[调用示例和实测](IMAGE-MATCHING.md) |
| `ctx.report(文字, 进度)`、`ctx.reportImage(文字, bitmap)` | 进度 0～100，可省略。只有显式传入的图片才会上报。先裁掉敏感内容，调用结束后自行回收位图 |

[PowerCoordinator](../android/app/src/main/java/dev/lowlatency/remote/automation/PowerCoordinator.java) 管理单调时钟、CPU 锁和运行器。[AutomationRunner](../android/app/src/main/java/dev/lowlatency/remote/automation/AutomationRunner.java) 处理唤屏、无凭据解锁、开始和结束提示、超时和资源回收。模块无需自行拉起前台服务、持锁或创建录屏会话。

需要在执行失败后发通知的模块可实现 `onFailure(Context)`。运行器在释放屏幕资源且调度器保存 `failed` 后，才在工作线程调用一次，包含运行超时。回调应限制耗时，不能再操作屏幕。内部重试、成功、取消、跳过和进程中断不会触发该回调。

[ScreenCaptureService](../android/app/src/main/java/dev/lowlatency/remote/device/ScreenCaptureService.java) 让远控编码器和自动化订阅同一个 Root 镜像。流程运行期间保持采集分辨率，远控画质可单独调整。结束任一方只释放自己的订阅和触点。人工和流程都能输入，同屏触点可能组成多指手势，焦点也可能被改变。模块应在关键步骤前重新检查画面。框架提供实时帧和截图。

本轮任务可用 `ctx.foreground(packageName)` 只读检查前台。返回 1 表示目标在前台，0 表示其他应用在前台，−1 表示暂时无法确认。只有流程工作线程可用 `ctx.completeSuccess(message, jpeg)` 将已确认的成功和原始 JPEG 一起提交。图片长边最多 1920 像素，最大 300 KiB。成功只登记一次，之后的清理仍需响应停止。运行器释放屏幕和子任务后才会让下一个流程启动。

## 在单次运行内安排工作

手机调度队列保持串行。每次运行都有一个流程工作线程和按需创建的两个计算线程。取新帧、等待屏幕变化、触摸、输入和应用命令只在流程工作线程上调用。子任务可以读取同一张已经取得的位图，期间不要修改或回收。结果统一交给流程工作线程决策和上报。

| 调用 | 行为 |
| --- | --- |
| `tasks.timer(30_000)` | 立即开始单调计时，毫秒预算包含已花费的操作时间。用 `elapsedMs()` 读耗时，`remainingMs()` 读非负余量，`expired()` 检查是否到期，`remaining()` 到期抛 TimeoutException |
| `tasks.waitUntil(5000, 100, condition)` | 立即检查一次，未满足时每隔 100 毫秒再检查，最多 5 秒。条件本身应快速返回。单纯暂停用 `ctx.waitFor(ms)` |
| `tasks.async(callable)` | 返回 Task。可用 `isDone()` 查询、`await(ms)` 收取结果或 `cancel()` 撤销。等待超时会撤销此任务。使用 try-with-resources 使提前返回也能安全回收 |
| `tasks.parallel(ms, a, b, …)` | 分支共享一个时限。按提交顺序返回同类型结果，任一分支抛异常时取消其余分支。返回 false 是正常结果，调用者自行判断 |
| `tasks.startProcess(absolutePath, args…)` | 返回 [WorkflowProcess](../android/app/src/main/java/dev/lowlatency/remote/engine/WorkflowProcess.java)，支持 `isAlive()`、`await(ms)` 获取退出码和 `close()`。标准输入输出丢弃，工具使用当前进程权限。示例用 /system/bin/true 自检 |

```java
// 在 run(ctx) 中复用已取得的 frame、template、region。它们的生命周期应覆盖所有子任务。
WorkflowTasks tasks = ctx.tasks();
WorkflowTasks.Timer total = tasks.timer(5000);
try (WorkflowTasks.Task<Boolean> text =
         tasks.async(() -> ctx.vision().matchesSimilar(frame, template, region))) {
    // 在等待文字结果前，可继续做独立工作。
    int color = ctx.vision().color(frame, 0.5, 0.5);
    boolean matched = text.await(total.remaining());
    ctx.report(matched ? "文字已确认" : "文字不匹配");
}
// text 已退出，此处才可以回收 frame 和 template。
```

计时器只提供预算。在长循环中定期执行 `ctx.check()` 和 `total.remaining()`，把剩余时间交给下一项有超时参数的调用。不要吞掉中断，阻塞 I/O 也要设置自己的超时。单次运行最多保留 16 个未收取的任务及 16 个直接子进程。子任务不能嵌套提交，也不能等待同池的其他任务。

### 退出和资源归属

- 正常返回、抛出异常、手机或网页停止、关闭总开关、停用计划、服务关闭及运行看门狗超时，都会经过同一个资源回收路径。先停止接收工作并向直接子进程和计算线程发出停止信号，等待真正退出，再关闭屏幕订阅、释放电源资源、记录终态。停用后立刻重新启用也不会让下一轮提前进入。
- 模块用 `ctx.tasks()` 创建子任务和进程。直接使用 `new Thread`、自建线程池或裸 `ProcessBuilder` 创建的资源不在运行器登记范围。Java 的[线程中断](https://developer.android.com/reference/java/lang/Thread#interrupt())需要工作代码配合，永不返回且忽略中断的代码会阻塞收尾。外部工具应直接执行并自行退出，避免派生脱离管理的后台服务。
- 清理仅操作当前运行持有的[进程句柄](https://developer.android.com/reference/java/lang/Process#destroyForcibly())，不关闭通过 `screen.launch()` 打开的外部应用，不影响人工远控或其他运行。操作系统直接杀掉整个 App 进程时 Java 清理代码可能无法运行，脱离的后代进程没有回收保证。下次启动把尚未提交终态的运行标为中断，不重复执行。

## 图文报告和权限

- 已配对浏览器按设备访问最近 72 小时记录。手机断网时只显示上次已收到的内容。用户撤销配对后，服务端拒绝继续读取，面板更新时清空详情。撤权无法收回曾经保存到浏览器外的副本。
- 手机先将状态、进度和模块主动提交的图片写入待发箱。图片压成最长边不超过 1440 像素、单张不超过 300 KiB 的 JPEG。待发箱最多 1000 条、48 张图片，保留期 72 小时。在线时合并发送，重连或待机检查可补发。超量优先舍弃旧内容，停止服务后未传完的批次等待重新启用。
- 协调服务按设备、运行编号和事件序号去重。每台设备最多 100 个已结束实例和 100 个未结束实例，每次最多 512 条事件，图片预算每台 32 MiB、全服务 256 MiB。达到容量可提前淘汰。设备数据库和服务端 SQLite、日志备份均应限制访问。
- 图片与文字使用 HTTPS，视频和远控文件仍走 WebRTC。网页只下发已注册标识，没有远程脚本、计划编辑或任意截图接口。[报文约定](../PROTOCOL.md#automation)

## 文字和细小图形对比

字号或图片质量有差异时，用 `matchesSimilar` 核对位置已知的一整块文字。预留足够空间给放大后的文字，避免混入相邻字段。颜色、细线和透明通配需要精确查找时，用 `findTemplate` 和目标页面同字号、同缩放比例的无损模板。先在局部区域定位稳定元素，待浮层消失再核对文字或标点。对于已知位置的细小变化，按检测框面积计算变化比例，确认需要检测的最小笔画能达到阈值。实测示例中，860 × 100 区域的 1% 需要 860 个像素，小数点只改变 25 个。把框收紧到 28 × 28，1% 只需 8 个像素。报告 JPEG 经过压缩和可能的缩放，不适合直接用于原像素匹配。[Redmi 准确率和耗时](REDMI-AUTOMATION.md)

## 验收重点

本机回归和真机验收分开记录，见[测试报告](TEST-REPORT.md)及[Redmi 图像实测](REDMI-AUTOMATION.md)。回归时应覆盖首次解锁、MIUI 自启动和精确权限、屏幕旋转、两种流程并行于远控、停止一方后另一方继续、飞行模式补报和重启恢复。核对开机抽样值与实际开始时间，并单独观察 CPU 保活时长、WSS 可连接性和最后一次流程结束后的深待机。
