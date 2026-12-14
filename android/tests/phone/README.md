# 隔离真机测试

仅用于测试机。生产构建脚本只处理 app 和 sample，本目录的测试页和测试模块不会被打入这两个 APK。测试使用真实 Android 输入、Root 助手和公开的 ScreenController、ImageInspector。结果文件没有屏幕内容、设备令牌或配对码。

## 单独复测流程编写示例

设置 ANDROID_SERIAL 和 RC_LAB_DEPS 后，从根目录运行 `py -3 -B android/tests/phone/run_workflow.py`。环境与下方图检测试相同，无需 RC_PHONE_WORK。用独立测试包在手机上核验模块注册、两个计算分支同时运行、超时后退出、子进程回收和示例的真实模板与并行图检。只运行本机固定的 true 与 sleep 工具，输入和输出丢弃。测试在自有的 HWUI 缓冲区内分别绘制正确、单字错误和未变化的结果条，不操作真实输入框。完成标记为 `WORKFLOW PASS`。

验证真实窗口需要单独安装测试包并配置下文的 Root、通知与中文输入辅助。到测试包的「自动化流程 → 流程编写示例 → 立即运行」，确认计数、滑块、文字回显及报告截图只包含结果条，重复一次检查是否复位。再执行一次并中途停止，确认运行状态回到空闲，未上报未经验证的页面。

## 单独复测精确查找和轮廓匹配

无需启动服务、安装应用、授权 Root 或解锁。使用 Android SDK、JDK 17、Python 3 和 cryptography，设置 ANDROID_SERIAL、RC_LAB_DEPS 和指向新目录的 RC_PHONE_WORK。在仓库根目录运行 `py -3 -B android/tests/phone/run_matching.py`。脚本临时构建 `dev.lowlatency.rclab`，把独立 APK 作为类路径交给手机的 app_process。Android 13 上使用系统字体和 HWUI 向离屏缓冲区绘制合成页面。通过 ImageReader 读回像素并校验帧序号和色标，不读取其他应用。系统字体初始化和 HWUI 依赖机型及系统版本，脚本在 Redmi Note 10 上验证过。退出时仅移除本次随机命名的临时文件。

脚本先校验样本，再将结果保存为 RC_PHONE_WORK 下的 matching.jsonl。它不会更新仓库中的测量值。保留该环境变量运行 `py -3 -B android/tests/phone/matching_results.py` 会用新试次重写本次基准的归档及摘要。移除该变量再运行同一命令可从已有归档离线复算。[结果、条件和误判](../../../docs/IMAGE-MATCHING.md)

## 不连接手机复核已有结果

从仓库根目录运行 `py -3 -B android/tests/phone/results.py`。脚本使用标准库，读取 [真机数值原始记录](../../../tests/redmi-vision-20261214.jsonl.gz)，先验证每轮的帧数、场景标签、像素计数和独立试次，再按测试模式合并原始样本。对照[汇总 JSON](../../../tests/redmi-vision-20261214.json)和[实测报告](../../../docs/REDMI-AUTOMATION.md)。

## 重新运行的条件

1. 使用 Android SDK、JDK 17、Python 3、cryptography、本工程可用的 Go 工具链和 Android 构建依赖缓存。额外验证视频时需 Chrome 和 Python Playwright。用 ANDROID_SERIAL 选择测试机，确认 `dev.lowlatency.rclab` 尚未安装、手机和电脑的 19867 端口空闲。若已有同名包，先核对其用途和签名，不覆盖未知安装。
2. 设置 RC_PHONE_WORK 为本轮独占的空临时目录，RC_TEST_GO 为 Go 可执行文件绝对路径，RC_LAB_DEPS 为 Android 依赖缓存目录。启动 `py -3 -B tests/phone_lab_server.py`，等临时目录的 ready 文件出现。服务只绑定电脑回环，设备侧用 `adb reverse tcp:19867 tcp:19867` 访问。重启后需重新建立映射。
3. 另一个终端用相同环境运行 `py -3 -B android/tests/phone/build.py`。核对临时目录 app-localhost-debug.apk 的包名和签名，再单独安装。允许「RC 真机测试」通知，打开测试包的远控和自动化并授权 Root。需开机验证时，在厂商系统设置确认测试包自启动、电池策略、精确闹钟和通知授权。不要将此临时签名的可调试 APK 用于生产。测试入口受系统 DUMP 权限保护。
4. 下列命令仅启动测试页和图像测试，手机应保持解锁、竖屏，测试期间避免遮盖或切换窗口。首次运行使用 init 启用测试包，root 检查授权，bench 直接采集，stable 等待四秒后采集并测量小区域和 waitForTemplate。每组新运行会重写上一组的设备本地 vision.jsonl，先保存上一组数值。

```powershell
adb shell am start -W -f 0x14000000 -a dev.lowlatency.rclab.stable -n dev.lowlatency.rclab/.PhoneLab --es mode stable
adb logcat -d -s RcLab:I
```

看到 VISION complete 后用 Python 在临时目录收集原始字节，避免旧版 PowerShell 的输出重定向改变文件编码。

```python
import os
import subprocess
from pathlib import Path
data = subprocess.check_output(["adb", "exec-out", "run-as", "dev.lowlatency.rclab", "cat", "files/vision.jsonl"])
(Path(os.environ["RC_PHONE_WORK"]) / "vision.jsonl").write_bytes(data)
```

然后运行 `py -3 -B android/tests/phone/summarize.py` 检查本轮完整性。图检按 1080 × 2400 测试机设计，卡片固定像素，其他分辨率需调整布局和校验。

## 联测入口与收尾

测试页还支持 frame、demo、ui、boot、daily、status、stop。boot 写入 6～7 分钟开机计划和立即跟随，daily 写入即将到达的本地分钟并把跟随改为延迟 1 分钟。两者只写测试包，均不主动重启手机。demo 的中文输入需该测试包自己的输入法或文字辅助。测试时避免进入其他应用。

访问本轮测试包首页生成短码，再返回 status 测试页。可从仓库根目录运行 `py -3 -B tests/phone_lab_browser.py`，用测试短码配对，或在隔离临时目录使用本轮已有的浏览器会话。脚本验证交互测试图片、真机视频和网页停止操作，要求本轮已有交互测试报告、两个端点有可用媒体路径。

结束后用 stop 关闭测试包，恢复原键盘，撤去本轮测试包临时电池豁免，核对包名及独立签名后卸载测试包。移除本轮反向映射，在临时目录创建 stop 文件让协调器释放资源。会话目录含测试签名与短期证书，收集脱敏结果后清理。
