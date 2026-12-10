# Redmi 真机点击回显测量

脚本用工程的 Chrome 控制网页点击手机专用测试 Activity 的“点击计数”。每次计数都会改变 12 格黑白标记。控制端只读取实际解码视频中标记所在的一条窄带，等待与下一编号吻合的帧，最后核对手机原生计数。一次超时就停止后续点击，保留已完成样本和缺失次数。

### 准备

1. 使用已启用、没有活动控制会话的测试设备。测试 APK 须包含 `rc-test-marker`。在手机首页取得新的配对码，再从高级设置打开本机测试画面，确认前台为专用测试页。请在码的两分钟有效期内运行脚本。
2. Windows 上准备桌面 Chrome、Python、Playwright Python 包以及已获授权的 USB ADB。可在项目专用 Python 虚拟环境安装 `playwright==1.58.0`。脚本只通过 ADB 读取项目测试 Activity 的前台状态、控件边界、计数和屏幕尺寸。它不会安装 APK、唤醒或解锁手机，也不会建立 ADB 转发。
3. 提供当前测试网页与协调服务的可信同源地址，浏览器必须能正常验证 HTTPS 证书。HTTP 只接受回环地址。提前准备好的 USB 实验入口、同一局域网或跨网环境都应在验收报告中单独说明。测试期间保持屏幕方向稳定，设备不要由其他人操作。

### 执行

从工程根目录在交互式终端运行，按提示输入配对码，输入不回显。每次使用新的浏览器上下文；生成的服务器端配对授权按服务原有策略失效。

```powershell
py -3 tests/redmi_marker.py --origin https://your-test-host.example --count 100 --output redmi-marker-run.json
```

默认测量 20 次，`--count` 可选 1–100。仅允许直连时增加 `--direct-only`。有多个设备时使用 `--serial` 指定目标。每次画面回显默认等待 3000 ms，可用 `--echo-timeout-ms` 修改。输出路径必须是新文件。

### 结果

`first_frame_ms` 从发起连接至浏览器可读取首帧。`echo_ms` 从画面内的 pointerdown 事件至视频帧回调首次识别预期编号，P50、P95 取最近秩，仅统计已确认样本。结合 `attempted`、`confirmed`、`attempts_without_confirmed_echo` 和 `native_count_matches` 判断结果。网络 RTT 单独记录。每十次确认采样一次实际路径，结束时记录选中的候选类型、编解码类型和解码帧数。

JSON 不含服务器地址、设备标识、候选地址、凭据或屏幕内容。脚本不保存截图，也不向服务器上传测试报告。
