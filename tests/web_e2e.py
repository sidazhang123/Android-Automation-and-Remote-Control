"""Local Go signaling + two isolated Chrome pages. Run with Python 3.10+."""

import argparse
import asyncio
import contextlib
import hashlib
import json
import math
import os
import secrets
import socket
import subprocess
import tempfile
import time
from pathlib import Path

import websockets
from playwright.async_api import async_playwright
from web_pairing import open_connection_settings

ROOT = Path(__file__).resolve().parents[1]
SAMPLE_COUNT = 20


def quantile(values, p):
    return round(sorted(values)[math.ceil(len(values) * p) - 1], 1)


async def wait_expression(page, expression, timeout=15):
    loop = asyncio.get_running_loop()
    until = loop.time() + timeout
    while loop.time() < until:
        if await page.evaluate(expression):
            return
        await asyncio.sleep(0.08)
    diagnostic = await page.locator("#session-state").all_text_contents()
    raise AssertionError(f"timed out: {expression}; session={diagnostic}")


async def run(report_path=None, relay=False, relay_tcp=False, pairing=False, frame_recovery=False, shutdown=False, automation=False):
    with tempfile.TemporaryDirectory(prefix="rc-browser-test-") as temp, tempfile.TemporaryFile() as signaling_log:
        temp = Path(temp)
        exe = temp / ("coordinator.exe" if os.name == "nt" else "coordinator")
        go = os.environ.get("RC_TEST_GO", "go")
        host_os, host_arch = subprocess.check_output(
            [go, "env", "GOHOSTOS", "GOHOSTARCH"], text=True
        ).split()
        build_env = {
            **os.environ,
            "GOOS": host_os,
            "GOARCH": host_arch,
            "CGO_ENABLED": "0",
        }

        async def build_go(directory, executable):
            build = await asyncio.create_subprocess_exec(
                go, "build", "-o", str(executable), ".", cwd=directory, env=build_env
            )
            if await build.wait():
                raise RuntimeError("Go build failed")

        await build_go(ROOT / "server", exe)
        with socket.socket() as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        origin = f"http://127.0.0.1:{port}"
        enrollment = secrets.token_urlsafe(36)
        env = {k: v for k, v in os.environ.items() if not k.startswith("RC_")}
        env.update(
            RC_ENROLLMENT_TOKEN=enrollment,
            RC_LISTEN=f"127.0.0.1:{port}",
            RC_DATABASE=str(temp / "state.sqlite"),
            RC_ORIGIN=origin,
            RC_WEB=str(ROOT / "web"),
        )
        server = None
        turn = None
        try:
            if relay:
                turn_exe = temp / (
                    "turn-fixture.exe" if os.name == "nt" else "turn-fixture"
                )
                await build_go(ROOT / "tests/turn", turn_exe)
                turn_secret = secrets.token_urlsafe(40)
                fixture_env = {**env, "RC_TEST_TURN_SECRET": turn_secret}
                if relay_tcp:
                    fixture_env["RC_TEST_TURN_TCP_PORT"] = "0"
                turn = await asyncio.create_subprocess_exec(
                    str(turn_exe),
                    cwd=temp,
                    env=fixture_env,
                    stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                turn_port = int(
                    (await asyncio.wait_for(turn.stdout.readline(), 5)).decode().strip()
                )
                env.update(
                    RC_TURN_SECRET=turn_secret,
                    RC_TURN_URLS=f"turn:127.0.0.1:{turn_port}?transport={'tcp' if relay_tcp else 'udp'}",
                )
            server = await asyncio.create_subprocess_exec(
                str(exe),
                env=env,
                cwd=temp,
                stdout=asyncio.subprocess.DEVNULL,
                stderr=signaling_log,
            )
            async with async_playwright() as playwright:
                browser = await playwright.chromium.launch(
                    channel="chrome",
                    headless=True,
                    args=[
                        "--allow-loopback-in-peer-connection",
                        "--disable-background-timer-throttling",
                        "--disable-renderer-backgrounding",
                        "--disable-backgrounding-occluded-windows",
                    ],
                )
                try:
                    if automation:
                        from web_automation import verify_automation
                        result = await verify_automation(browser, origin, enrollment)
                    elif pairing:
                        from web_pairing import verify_profiles

                        result = await verify_profiles(
                            playwright, browser, origin, enrollment, temp
                        )
                    else:
                        result = await verify(browser, origin, enrollment, temp, relay, frame_recovery, turn, shutdown)
                    result["chrome"] = browser.version
                    result["public_network_acceptance"] = "not_tested"
                    if turn:
                        turn.stdin.write(b"stats\n")
                        await turn.stdin.drain()
                        counts = json.loads(
                            await asyncio.wait_for(turn.stdout.readline(), 5)
                        )
                        minimum = 0 if frame_recovery or shutdown else 60000
                        assert min(counts["rx_bytes"], counts["tx_bytes"]) > minimum, counts
                        result["turn_process"] = counts
                        result["turn_listener_transport"] = (
                            "tcp" if relay_tcp else "udp"
                        )
                        if result["rtc"].get("relayProtocol"):
                            assert (
                                result["rtc"]["relayProtocol"]
                                == result["turn_listener_transport"]
                            )
                finally:
                    await browser.close()
        finally:
            if server and server.returncode is None:
                server.terminate()
                await server.wait()
            if turn and turn.returncode is None:
                turn.stdin.close()
                try:
                    await asyncio.wait_for(turn.wait(), 3)
                except asyncio.TimeoutError:
                    turn.terminate()
                    await turn.wait()
        if relay and not (frame_recovery or shutdown):
            # 核对远端收到浏览器诊断，同时从合成手机的真实信令独立识别 TURN 候选。
            signaling_log.seek(0)
            for line in signaling_log.read().decode("utf-8").splitlines():
                if "event=relay_summary " not in line or "relayOnly=true" not in line:
                    continue
                web_json, phone_json = line.split(" web=", 1)[1].split(" phone=", 1)
                browser_report = json.loads(web_json).get("reported", {})
                phone_report = json.loads(phone_json)
                if (" endActor=web " in line and " endCause=web_user_disconnect " in line
                        and browser_report.get("local-relay") and browser_report.get("first-frame")
                        and browser_report.get("control-open")
                        and (phone_report["sdpRelayQueued"] or phone_report["trickleRelayQueued"])):
                    result["relay_diagnostics_verified"] = True
                    break
            assert result.get("relay_diagnostics_verified"), "No relay-only summary with both candidates, a displayed frame and an open control channel"
        rendered = json.dumps(result, ensure_ascii=False, indent=2)
        print(rendered)
        if report_path:
            Path(report_path).write_text(rendered + "\n", encoding="utf-8")


async def check_congestion(owner_page, device_page):
    """只替换测试浏览器报告的 RTT，验证真实控制通道传递的降档、逐步恢复和文件让行。"""
    await owner_page.evaluate("""() => {
        const proto = RTCPeerConnection.prototype;
        const original = proto.getStats;
        proto.getStats = async function(...args) {
            const stats = new Map(await original.apply(this, args));
            for (const [id, s] of stats)
                if (s.type === 'candidate-pair')
                    stats.set(id, {...s, currentRoundTripTime: 0.75});
            return stats;
        };
    }""")
    try:
        await wait_expression(device_page, """(() => {
            const q = fixtureState().quality;
            return q?.fps === 12 && q.fileMaxBps === 0;
        })()""", 4)
        await wait_expression(device_page, """(() => {
            const q = fixtureState().quality;
            return q?.fps === 4 && q.bitrate === 150000 && q.fileMaxBps === 0;
        })()""", 4)
    finally:
        await owner_page.evaluate("delete RTCPeerConnection.prototype.getStats")
    for fps in (6, 8, 12):
        await wait_expression(device_page, f"""(() => {{
            const q = fixtureState().quality;
            return q?.fps === {fps} && q.fileMaxBps === 0;
        }})()""", 9)
    await wait_expression(device_page, """(() => {
        const q = fixtureState().quality;
        return q?.bitrate === 600000 && !('fileMaxBps' in q);
    })()""", 6)


async def check_quality_summary(page, mode="自动画质"):
    """检查默认折叠的画质入口及当前设备的有效模式，无需展开查看或标记路径。"""
    panel = page.locator("#advanced-settings")
    assert not await panel.evaluate("el => el.open")
    assert await panel.locator("summary").is_visible()
    assert await panel.locator("#quality-mode").inner_text() == mode
    assert not await panel.locator("#quality-form").is_visible()
    assert await page.locator("#scope").count() == 0


async def check_mobile_tools(page):
    original = page.viewport_size
    try:
        for width, height in ((390, 844), (740, 390)):
            await page.set_viewport_size({"width": width, "height": height})
            box = await page.locator("#stage").bounding_box()
            assert box == {"x": 0, "y": 0, "width": width, "height": height}, box
            assert await page.locator("#overlay-status").is_visible()
            assert not await page.locator("#disconnect").is_visible()
            await page.locator("#open-tools").click()
            assert await page.locator("#mobile-tools[open] #text").is_visible()
            assert await page.locator("#mobile-tools #disconnect").is_enabled()
            await check_quality_summary(page)
            await page.locator("#advanced-settings summary").click()
            assert await page.locator("#advanced-settings .stats").is_visible()
            assert await page.locator("#quality-form").is_visible()
            assert not await page.locator("#quality-auto").is_visible()
            assert await page.locator("#sheet-body").evaluate("el => el.scrollWidth <= el.clientWidth")
            await page.locator("#advanced-settings summary").click()
            await page.locator("#text").focus()
            assert await page.locator("#text").evaluate("e => document.activeElement === e")
            if width == 390:
                await page.go_back()
            else:
                await page.keyboard.press("Escape")
            await page.locator("#mobile-tools").wait_for(state="hidden")
            assert await page.locator("#open-tools").get_attribute("aria-expanded") == "false"
            assert await page.locator("#video").evaluate("v => Boolean(v.srcObject)")
            assert await page.evaluate("document.documentElement.scrollWidth === innerWidth")
        # A switch to the desktop layout must return the same controls and focus order.
        await page.locator("#open-tools").click()
    finally:
        await page.set_viewport_size(original)
    await page.locator("#mobile-tools").wait_for(state="hidden")
    assert await page.locator("#workspace-heading #disconnect").is_visible()
    assert await page.locator("#tools-home .stats").is_visible()
    await check_quality_summary(page)
    assert await page.locator("#tools-home #text").is_visible()


async def verify(browser, origin, enrollment, temp, relay, frame_recovery=False, turn=None, shutdown=False):
    owner = await browser.new_context(accept_downloads=True, has_touch=shutdown)
    device = await browser.new_context()
    owner_page, device_page = await owner.new_page(), await device.new_page()
    touch = None
    if shutdown:
        # Exercise the desktop layout first, then use actual touch input on the mobile sheet.
        touch = await owner.new_cdp_session(owner_page)
        await touch.send("Emulation.setTouchEmulationEnabled", {"enabled": False})
    js_errors = []
    for p in [owner_page, device_page]:
        p.on("pageerror", lambda exc: js_errors.append(str(exc)))
    anon = await owner.request.get(origin + "/api/devices")
    assert anon.status == 401
    registration = await device.request.post(
        origin + "/api/device/register",
        data={"enrollmentToken": enrollment, "name": "合成画面测试机"},
    )
    assert registration.ok
    registered = await registration.json()
    headers = {"Authorization": "Bearer " + registered["deviceToken"]}
    response = await device.request.post(
        origin + "/api/device/pairing", headers=headers
    )
    assert response.ok
    code = (await response.json())["code"]
    # Observe the first ICE configuration on each visit, without changing the transport.
    await owner_page.add_init_script(r"""(() => {
      window.testInitialIce = [];
      window.testAnswerCandidates = [];
      const Native = RTCPeerConnection;
      window.RTCPeerConnection = class extends Native {
        setRemoteDescription(description) {
          if (description?.type === 'answer')
            window.testAnswerCandidates.push(/^a=candidate:.* typ relay(?:\s|$)/m.test(description.sdp));
          return super.setRemoteDescription(description);
        }
        constructor(config) {
          super(config);
          const initial = this.getConfiguration();
          window.testInitialIce.push({
            policy: initial.iceTransportPolicy,
            turn: initial.iceServers.some(s => [].concat(s.urls).some(url => /^turns?:/i.test(url)))
          });
          window.testReceivingCandidateType = async () => {
            const stats = await this.getStats();
            const video = [...stats.values()].find(s => s.type === 'inbound-rtp' && s.kind === 'video');
            const pair = stats.get(stats.get(video?.transportId)?.selectedCandidatePairId);
            return pair?.state === 'succeeded' ? stats.get(pair.localCandidateId)?.candidateType : null;
          };
        }
      };
    })()""")
    await owner_page.goto(origin)
    switch = owner_page.locator("#relay-only")
    assert not await owner_page.locator("#connection-settings").evaluate("el => el.open")
    await open_connection_settings(owner_page)
    assert await switch.is_visible() and not await switch.is_checked()
    assert await owner_page.locator("#direct-only").count() == 0
    await owner_page.evaluate("localStorage.setItem('remote.directOnly', '1')")
    await owner_page.reload()
    await open_connection_settings(owner_page)
    assert not await switch.is_checked(), "old direct-only opt-in must not force TURN"
    await switch.check()
    await owner_page.reload()
    await open_connection_settings(owner_page)
    assert await switch.is_checked()
    await owner_page.goto(origin + "/?test=direct")
    await open_connection_settings(owner_page)
    assert not await switch.is_visible()
    await owner_page.goto(origin)
    await open_connection_settings(owner_page)
    assert await switch.is_checked(), "opening a diagnostic must preserve the preference"
    await device_page.route(
        "**/__fixture",
        lambda route: route.fulfill(
            content_type="text/html", body="<title>Isolated device fixture</title>"
        ),
    )
    await device_page.goto(origin + "/__fixture")
    ws_url = origin.replace("http://", "ws://") + "/ws"
    # The Python bridge provides the native device's Authorization header only for Go signaling.
    # Real media, controls and file chunks originate and terminate in the two Chrome pages.
    async with websockets.connect(
        ws_url, extra_headers=headers, open_timeout=5
    ) as device_ws:

        async def send_message(msg):
            await device_ws.send(json.dumps(msg))

        await device_page.expose_function("toCoordinator", send_message)
        await device_page.evaluate("r=>window.relayFixture=r", relay)
        if relay:
            await device_page.evaluate("window.fixtureRelayMode='late'")
        await device_page.evaluate("v=>window.frameRecoveryFixture=v", frame_recovery)
        await device_page.evaluate("v=>window.shutdownFixture=v", shutdown)
        await device_page.evaluate(
            (ROOT / "tests/web_fixture.js").read_text(encoding="utf-8")
        )
        sessions = []

        async def bridge():
            async for wire in device_ws:
                m = json.loads(wire)
                if m["type"] == "session":
                    initial_turn = any(
                        "turn:" in str(s) or "turns:" in str(s) for s in m["iceServers"]
                    )
                    sessions.append({"start": time.monotonic(), "initial_turn": initial_turn,
                                     "relay_only": m.get("relayOnly", False), "gate": m.get("relayGate", False),
                                     "relay": 0, "offers": 0})
                if m["type"] == "relay":
                    sessions[-1]["relay"] += 1
                    sessions[-1]["after_seconds"] = round(
                        time.monotonic() - sessions[-1]["start"], 3
                    )
                if m["type"] == "offer":
                    if sessions[-1]["relay_only"]:
                        assert sessions[-1]["relay"] >= 1, "Android requires TURN update before first offer"
                    sessions[-1]["offers"] += 1
                await device_page.evaluate("m => window.fromCoordinator(m)", m)

        reader = asyncio.create_task(bridge())
        try:
            button = owner_page.locator("button[data-device-id]")
            await owner_page.locator("#pair-code").fill(code)
            await button.wait_for(state="attached")
            replay = await device.request.post(
                origin + "/api/pair", data={"code": code}, headers={"Origin": origin}
            )
            assert replay.status == 403
            live = "document.querySelector('#video').videoWidth===320 && !document.querySelector('#controls').disabled"
            if relay:
                await wait_expression(owner_page, live, 25)
                assert sessions[0]["relay_only"] and sessions[0]["initial_turn"], sessions
                assert sessions[0]["gate"], "Both endpoints must negotiate the relay gate"
                assert sessions[0]["offers"] == 1 and len(sessions) == 1, sessions
                late_phone_seconds = time.monotonic() - sessions[0]["start"]
                assert 1.8 <= late_phone_seconds < 15, late_phone_seconds
                assert await owner_page.evaluate("testInitialIce") == [{"policy": "relay", "turn": True}]
                await wait_expression(owner_page, "testReceivingCandidateType().then(type => type === 'relay')", 5)
                assert await owner_page.evaluate("testAnswerCandidates") == [True], "First answer must carry the phone relay candidate"
                await check_quality_summary(owner_page)
                await owner_page.locator("#advanced-settings summary").click()
                await owner_page.locator("#edge").fill("720")
                await owner_page.locator("#quality-fps").fill("24")
                await owner_page.locator("#quality-rate").fill("1510")
                await owner_page.locator("#quality-form [type=submit]").click()
                saved_quality_on_relay = """(() => {
                    const q = window.fixtureState().quality;
                    return q?.path === 'relay' && q.longEdge === 720 && q.fps === 24 && q.bitrate === 1510000;
                })()"""
                await wait_expression(device_page, saved_quality_on_relay)
                assert await owner_page.locator("#quality-fps").input_value() == "24"
                await owner_page.locator("#advanced-settings summary").click()
                await check_quality_summary(owner_page, "手动画质")
                await owner_page.locator("#disconnect").click()
                # 再连一次，手机始终不上报候选。网页应保持这一次连接，直到原始 15 秒到期。
                await device_page.evaluate("window.fixtureRelayMode='missing'")
                timeout_start = time.monotonic()
                await button.click()
                await owner_page.locator("#disconnect").wait_for(state="visible")
                await owner_page.locator("#session-result").wait_for(state="visible", timeout=18500)
                missing_phone_seconds = time.monotonic() - timeout_start
                assert 14.5 <= missing_phone_seconds < 17.5, missing_phone_seconds
                assert len(sessions) == 2 and sessions[-1]["gate"], sessions
                await device_page.evaluate("window.fixtureRelayMode=''")
            else:
                await wait_expression(owner_page, "document.querySelector('#account-status').textContent.includes('未配置可用中继')")
                assert not sessions and not await owner_page.evaluate("testInitialIce"), "direct connection after TURN unavailable"
            await open_connection_settings(owner_page)
            await switch.uncheck()
            await owner_page.reload()
            await open_connection_settings(owner_page)
            assert not await switch.is_checked()
            await button.click()
            try:
                await wait_expression(
                    owner_page,
                    live,
                    30,
                )
            except AssertionError as error:
                sender = await device_page.evaluate(
                    "async () => ({rtc:await fixtureStats(),state:fixtureState(),errors:fixtureErrors})"
                )
                raise AssertionError(f"{error}; sender={sender}; page_errors={js_errors}") from error
            assert not sessions[-1]["relay_only"] and not sessions[-1]["initial_turn"], sessions
            assert await owner_page.evaluate("testInitialIce[0]") == {"policy": "all", "turn": False}
            if relay:
                assert sessions[-1]["relay"] >= 1 and sessions[-1]["offers"] >= 2, sessions
                await wait_expression(device_page, saved_quality_on_relay)
                await check_quality_summary(owner_page, "手动画质")
                assert await owner_page.locator("#quality-fps").input_value() == "24"
                assert await owner_page.locator("#edge").input_value() == "720"
                assert await owner_page.locator("#quality-rate").input_value() == "1510"
                await owner_page.locator("#advanced-settings summary").click()
                await owner_page.locator("#quality-auto").click()
                await wait_expression(device_page, "window.fixtureState().quality?.bitrate === 600000")
                assert await owner_page.evaluate("!Object.keys(localStorage).some(k => k.startsWith('remote.quality:'))")
                await owner_page.locator("#advanced-settings summary").click()
                await check_quality_summary(owner_page)
            if shutdown:
                from web_shutdown import verify_shutdown
                result = await verify_shutdown(owner_page, device_page, live, wait_expression, touch)
                result["rtc"] = await device_page.evaluate("fixtureStats()")
                rtc = result["rtc"]
                assert rtc["pairState"] == "succeeded" and ("relay" in (rtc["local"], rtc["remote"])) == relay, rtc
                assert not js_errors and not await device_page.evaluate("fixtureErrors"), js_errors
                return result
            if frame_recovery:
                from frame_recovery import verify_recovery
                started_sessions = len(sessions)
                result = await verify_recovery(owner_page, device_page, relay, turn)
                assert len(sessions) == started_sessions, "unexpected session replacement"
                fixture_errors = await device_page.evaluate("window.fixtureErrors")
                assert not js_errors and not fixture_errors, (js_errors, fixture_errors)
                result["refresh_requests"], result["confirmed_keyframe_requests"] = await device_page.evaluate(
                    "() => { const s = fixtureState(); return [s.refreshes, s.generatedKeys]; }"
                )
                return result
            # Inspect the rendered page after its first frame, including the waiting overlay.
            await asyncio.wait_for(
                owner_page.locator("#video").evaluate(
                    "v => new Promise(done => v.requestVideoFrameCallback(() => done()))"
                ),
                timeout=5,
            )
            assert not await owner_page.locator("#screen-empty").is_visible()
            await check_mobile_tools(owner_page)
            label = "服务器中继" if relay else "直连"
            await wait_expression(
                owner_page,
                f"document.querySelector('#route').textContent.includes('{label}')",
                10,
            )
            snapshots = await owner_page.evaluate("""async () => {
              const v=document.querySelector('#video'), c=document.createElement('canvas'); c.width=320;c.height=180;
              const ctx=c.getContext('2d',{willReadFrequently:true});
              const sample=()=>{ctx.drawImage(v,0,0,320,180);let seq=0;
                for(let i=0;i<10;i++)if(ctx.getImageData(22+28*i,22,1,1).data[0]>160)seq|=1<<i;return seq;};
              window.testFrame=sample;
              v.addEventListener('pointerup',()=>{window.testClickTime=performance.now();},true);
              return {w:v.videoWidth,h:v.videoHeight,initial:sample()};
            }""")
            assert snapshots == {"w": 320, "h": 180, "initial": 0}, snapshots
            delays = []
            for seq in range(1, SAMPLE_COUNT + 1):
                await owner_page.locator("#video").click()
                elapsed = await owner_page.evaluate(
                    """expected => new Promise((resolve,reject)=>{
                  const deadline=performance.now()+3000,v=document.querySelector('#video');
                  function frame(){if(window.testFrame()===expected){resolve(performance.now()-window.testClickTime);return;}
                    if(performance.now()>deadline){reject(Error('numbered echo timeout '+expected));return;}
                    v.requestVideoFrameCallback(frame);}
                  frame();
                })""",
                    seq,
                )
                delays.append(elapsed)
            scrolling_quality = None
            if relay:
                # This gesture is generated through Chrome's real input pipeline.
                # Sustained movement must be observed before the regular relay profile can increase.
                box = await owner_page.locator("#video").bounding_box()
                x, y = box["x"] + box["width"] / 2, box["y"] + box["height"] / 2
                await owner_page.mouse.move(x, y)
                await owner_page.mouse.down()
                try:
                    for i in range(48):
                        await owner_page.mouse.move(x + (i % 12) * 5, y)
                        await asyncio.sleep(0.10)
                    await wait_expression(
                        device_page, "window.fixtureState().quality?.fps === 15", 1
                    )
                    scrolling_quality = await device_page.evaluate(
                        "window.fixtureState().quality"
                    )
                    assert (
                        scrolling_quality["bitrate"] == 1000000
                        and scrolling_quality["longEdge"] == 800
                    )
                finally:
                    await owner_page.mouse.up()
                await wait_expression(
                    device_page, "window.fixtureState().quality?.fps === 12", 5
                )
            await device_page.evaluate("window.holdTextReply = true")
            text_field = owner_page.locator("#text")
            send_text = owner_page.locator("#send-text")
            sample_text = "测试中文 A1，✓🙂"
            await text_field.fill(sample_text)
            await text_field.dispatch_event("compositionstart")
            await text_field.press("Enter")
            await owner_page.locator("#text-form").evaluate("(form) => form.requestSubmit()")
            assert not await send_text.is_disabled()
            assert await text_field.input_value() == sample_text
            await text_field.dispatch_event("compositionend")
            await send_text.click()
            await wait_expression(device_page, "typeof window.replyToText === 'function'")
            assert await device_page.evaluate("window.fixtureState().text") == sample_text
            assert await text_field.input_value() == sample_text
            assert await send_text.is_disabled()
            await device_page.evaluate("window.replyToText(false, '请先点选手机上的输入框')")
            await wait_expression(
                owner_page, "document.querySelector('#text-status').textContent === '请先点选手机上的输入框'"
            )
            assert await text_field.input_value() == sample_text
            await send_text.click()
            await wait_expression(device_page, "typeof window.replyToText === 'function'")
            await text_field.fill("下一段文字")
            await device_page.evaluate("window.replyToText(true, '')")
            await wait_expression(owner_page, "!document.querySelector('#send-text').disabled")
            assert await text_field.input_value() == "下一段文字"
            await device_page.evaluate("window.holdTextReply = false")
            await send_text.click()
            await wait_expression(owner_page, "document.querySelector('#text').value === ''")
            assert await device_page.evaluate("window.fixtureState().text") == "下一段文字"
            await owner_page.get_by_text("共享目录文件", exact=True).click()
            up = ("isolated Chrome upload\n" * 2800).encode()
            upload_name = "上传样本.txt"
            await owner_page.locator("#upload").set_input_files(
                {"name": upload_name, "mimeType": "text/plain", "buffer": up}
            )
            await wait_expression(
                owner_page,
                "document.querySelector('#file-status').textContent.includes('上传完成')",
            )
            assert (
                await device_page.evaluate("window.fixtureState().uploaded")
            ) == hashlib.sha256(up).hexdigest()
            await owner_page.locator("#list-files").click()
            await (
                owner_page.locator("#file-list .item")
                .filter(has_text="设备样本.txt")
                .get_by_text("下载", exact=True)
                .click()
            )
            save = owner_page.locator("#save-file")
            await save.wait_for(state="visible")
            async with owner_page.expect_download() as event:
                await save.click()
            downloaded = await event.value
            assert downloaded.suggested_filename == "设备样本.txt"
            destination = temp / "download.bin"
            await downloaded.save_as(destination)
            down = ("来自 Chrome 测试设备\n" * 2500).encode()
            assert destination.read_bytes() == down
            download_hash = hashlib.sha256(down).hexdigest()
            assert (
                await device_page.evaluate("window.fixtureState().downloaded")
            ) == download_hash
            stats = await device_page.evaluate("() => window.fixtureStats()")
            assert stats["pairState"] == "succeeded" and stats["frames"] > 0, stats
            actual_relay = "relay" in (stats["local"], stats["remote"])
            assert actual_relay == relay and bool(sessions[-1]["relay"]) == relay, (
                stats,
                sessions,
            )
            quality = await device_page.evaluate("window.fixtureState().quality")
            assert quality and quality["path"] == (
                "relay" if relay else "direct"
            ), quality
            assert "fileMaxBps" not in quality, quality
            if relay:
                await check_congestion(owner_page, device_page)
            revoked = await device.request.post(
                origin + "/api/device/revoke", headers=headers
            )
            assert revoked.ok
            await wait_expression(
                owner_page,
                "document.querySelector('#controls').disabled && !document.querySelector('#video').srcObject",
            )
            events = owner_page.locator("#activity-log li")
            await events.filter(has_text="首帧已显示").first.wait_for()
            route_events = events.filter(has_text="实际传输路径").filter(has_text="中继" if relay else "直连")
            await route_events.first.wait_for()
            assert not js_errors and not await device_page.evaluate(
                "window.fixtureErrors"
            )
            return dict(
                scope="Windows Chrome ↔ Windows Chrome on one host, synthetic device; real Go signaling and WebRTC",
                unauthenticated_http=anon.status,
                reused_pairing_code_http=replay.status,
                first_frame=snapshots,
                numbered_echoes=len(delays),
                echo_p50_ms=quantile(delays, 0.5),
                echo_p95_ms=quantile(delays, 0.95),
                sample_ms=[round(v, 1) for v in delays],
                chinese_text=True,
                upload_bytes=len(up),
                upload_sha256=hashlib.sha256(up).hexdigest(),
                download_bytes=len(down),
                download_sha256=download_hash,
                rtc=stats,
                quality=quality,
                relay_credentials_issued=sessions[-1]["relay"],
                scrolling_quality=scrolling_quality,
                relay_after_seconds=sessions[-1].get("after_seconds"),
                initial_relay_first_offer=(True if relay else None),
                delayed_phone_relay_seconds=(round(late_phone_seconds, 2) if relay else None),
                missing_phone_relay_seconds=(round(missing_phone_seconds, 2) if relay else None),
                revocation_closed_media=True,
                session_history_retained=True,
            )
        finally:
            await device_ws.close()
            with contextlib.suppress(asyncio.CancelledError):
                reader.cancel()
                await reader


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", help="Optional explicit result path")
    parser.add_argument(
        "--relay",
        action="store_true",
        help="Exercise immediate TURN and automatic fallback with a loopback Pion TURN fixture",
    )
    parser.add_argument(
        "--relay-tcp",
        action="store_true",
        help="Run the relay test with only the loopback TCP TURN listener",
    )
    parser.add_argument(
        "--pairing",
        action="store_true",
        help="Exercise short codes and two persistent, independent Chrome profiles",
    )
    parser.add_argument("--frame-recovery", action="store_true", help="Exercise static startup, capture stalls and an interrupted Chrome media path")
    parser.add_argument("--shutdown", action="store_true", help="Exercise shutdown confirmation with a synthetic device that only records commands")
    parser.add_argument("--automation", action="store_true", help="Verify automation controls with a temporary authorized test device")
    args = parser.parse_args()
    if args.automation and (args.pairing or args.frame_recovery or args.shutdown or args.relay or args.relay_tcp):
        parser.error("Choose one scenario per run")
    if args.pairing and (args.relay or args.relay_tcp):
        parser.error("Choose the pairing scenario or a relay scenario")
    if args.shutdown and (args.pairing or args.frame_recovery):
        parser.error("Choose one scenario per run")
    asyncio.run(
        run(args.json, args.relay or args.relay_tcp, args.relay_tcp, args.pairing, args.frame_recovery, args.shutdown, args.automation)
    )
