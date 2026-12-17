# Android Automation and Remote Control

[简体中文](README.md) · [Deployment](deploy/README.md) · [Android test APK](android/dist/app-debug.apk?raw=true) · [Workflow development](docs/AUTOMATION.md#新增一个-java-模块)

**Schedule tasks on your Android phone, check the results in a browser, and take control when needed.** The phone runs the workflows, so you can close the browser between checks. You host the web console and coordination service yourself.

For example, a test phone can tap a button, drag a slider and enter Chinese text at 9 a.m. each day. If those checks pass, it can run a screen capture check next. The browser shows both results, how long each took, and any screenshots the workflow submitted.

![Web console with two paired phones, their most recent battery readings and two completed workflows](docs/images/web-console.png)

*The console uses a Chinese interface. The screenshot shows sample devices and results. Select 查看日志 to see the steps for a run.*

## What you can do

| Goal | How it works |
| --- | --- |
| Run tasks unattended | On the phone, schedule a workflow for a daily time, a fixed or random delay after boot, or completion of another scheduled workflow. |
| Check progress without streaming video | Open **自动化流程与记录** on a paired browser. Start a workflow, cancel a pending request, stop a run, or review its reports. |
| Connect to a phone | Use Chrome on a computer or another phone to watch the live screen, tap, swipe, enter text, and transfer files in the folder the owner shared. Stop an active workflow before taking over to avoid competing inputs. |
| Check several devices | See availability, battery readings and recent results in one place. Request a wake-up for a sleeping device. Previously uploaded reports remain available while the phone is offline. |

## Control a phone from a mobile browser

Once **画面和控制已连接** appears, tap, swipe or pinch directly on the remote screen. Tap the floating **工具** (Tools) button circled on the left to open the panel on the right. If it covers a control, drag it up, down or across to the opposite edge.

![Two views of the same remote session. The floating Tools button opens a panel with automation, Android navigation, text input, video quality, app management and shared files.](docs/images/mobile-remote-tools.png)

Use the panel to switch apps, send text, transfer files or review automation runs. Video quality adapts to the network by default. Expand **高级设置** (Advanced settings) to save a manual target or restore automatic quality. Tap **收起** (Collapse) to return to the screen and stay connected. Tap **断开** (Disconnect) to end the session.

*Both views were captured during a local WebRTC session with a simulated Android home screen.*

## Set up your first phone

1. **Host the service.** The [Go service](server/) serves the [web console](web/) directly. Configure trusted HTTPS and WSS that both endpoints can reach. WebRTC tries a direct path first and can fall back to TURN. See the [deployment guide](deploy/README.md) and the [single-port option](deploy/README.md#只有公网-tcp-443-时).
2. **Set up an Android device you manage.** The [public test APK](android/dist/app-debug.apk?raw=true) is version **0.4.9 for arm64-v8a**. Open **启用远控**, enter the HTTPS origin, allow notifications and grant Root access. Automated screen capture and touch input require Root. A secure lock screen requires the owner to unlock the phone.
3. **Pair Chrome.** Open the web console. If password login is enabled, append `/new_rc` to the origin in the browser only. Enter the eight digits shown on the phone, including leading zeros. The code works once and expires after two minutes.
4. **Run a check.** End any manual session. In **自动化流程** on the phone, turn on **启用自动化**. Select **屏幕采集自检 → 立即运行**. It captures one frame and reports its dimensions without sending the image. Open **活动日志** in the browser to see the result.

<details>
<summary>Preview the console locally on Linux x86_64</summary>

```bash
git clone https://github.com/sidazhang123/Android-Automation-and-Remote-Control.git
cd Android-Automation-and-Remote-Control
bash deploy/loopback-test.sh 18787
```

Open [localhost](http://127.0.0.1:18787/) on the same machine. The device list starts empty. This preview only listens on loopback. Press Ctrl+C to stop it. Use trusted HTTPS to connect a phone.

</details>

## Try the two-step schedule

Configure [Chinese text input](android/README.md#初次使用). On the phone, add a daily plan (**每天定时**) to the interaction test (**本机交互测试**). Under the capture check (**屏幕采集自检**), add a follow-up plan (**跟随其他流程**) to run immediately after a successful interaction test. Leave the management screen before the scheduled time. A manual start runs only the selected workflow.

- **Offline operation.** Existing schedules run locally while the service is enabled. Steps that require a network can still fail. The phone retries pending reports when connectivity returns.
- **Standby.** After disconnecting, the phone stays ready for quick reconnection for five minutes. In deep standby it aims to check for requests every ten minutes. Android can delay those checks. Scheduled runs more than 30 minutes late are skipped.
- **Data and access.** Each phone accepts one manual control session at a time. Video, input and files travel over WebRTC. The server stores workflow logs and explicitly submitted images for up to 72 hours, subject to capacity limits. The owner can revoke browser access on the phone.

## Build your own workflow

The public app includes three examples. Use [FrameCheckWorkflow](android/app/src/main/java/dev/lowlatency/remote/workflows/FrameCheckWorkflow.java) for a minimal check, [DemoWorkflow](android/app/src/main/java/dev/lowlatency/remote/workflows/DemoWorkflow.java) for touch and text input, or [WorkflowDemo](android/app/src/main/java/dev/lowlatency/remote/workflows/WorkflowDemo.java) for visual checks, timeouts and reporting.

Implement [AutomationModule](android/app/src/main/java/dev/lowlatency/remote/engine/AutomationModule.java) in Java, add it to [AutomationRegistry](android/app/src/main/java/dev/lowlatency/remote/automation/AutomationRegistry.java), then [rebuild and sign the APK](android/README.md#windows-构建). The browser can only launch modules included in the app. Plans are edited on the phone.

The main test device is a Redmi Note 10 running Android 13, MIUI 14 and Magisk Root. Check background limits and boot behavior on your own hardware. The guides below are in Chinese.

[Android architecture](android/README.md#代码结构) · [Image matching](docs/IMAGE-MATCHING.md) · [Browser controls](web/README.md) · [Operations](docs/OPERATIONS.md) · [Protocol](PROTOCOL.md) · [Test results](docs/TEST-REPORT.md)
