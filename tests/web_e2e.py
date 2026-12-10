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


async def run(report_path=None, relay=False, relay_tcp=False, pairing=False):
    with tempfile.TemporaryDirectory(prefix="rc-browser-test-") as temp:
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
                stderr=asyncio.subprocess.DEVNULL,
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
                    if pairing:
                        from web_pairing import verify_profiles

                        result = await verify_profiles(
                            playwright, browser, origin, enrollment, temp
                        )
                    else:
                        result = await verify(browser, origin, enrollment, temp, relay)
                    result["chrome"] = browser.version
                    if turn:
                        turn.stdin.write(b"stats\n")
                        await turn.stdin.drain()
                        counts = json.loads(
                            await asyncio.wait_for(turn.stdout.readline(), 5)
                        )
                        assert (
                            counts["rx_bytes"] > 60000 and counts["tx_bytes"] > 60000
                        ), counts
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
        rendered = json.dumps(result, ensure_ascii=False, indent=2)
        print(rendered)
        if report_path:
            Path(report_path).write_text(rendered + "\n", encoding="utf-8")


async def verify(browser, origin, enrollment, temp, relay):
    owner = await browser.new_context(accept_downloads=True)
    device = await browser.new_context()
    owner_page, device_page = await owner.new_page(), await device.new_page()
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
    await owner_page.goto(origin)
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
        await device_page.evaluate(
            (ROOT / "tests/web_fixture.js").read_text(encoding="utf-8")
        )
        sessions = []

        async def bridge():
            async for wire in device_ws:
                m = json.loads(wire)
                if m["type"] == "session":
                    assert not any(
                        "turn:" in str(s) or "turns:" in str(s) for s in m["iceServers"]
                    )
                    sessions.append({"start": time.monotonic(), "relay": 0})
                if m["type"] == "relay":
                    sessions[-1]["relay"] += 1
                    sessions[-1]["after_seconds"] = round(
                        time.monotonic() - sessions[-1]["start"], 3
                    )
                await device_page.evaluate("m => window.fromCoordinator(m)", m)

        reader = asyncio.create_task(bridge())
        try:
            button = owner_page.locator("button[data-device-id]")
            if relay:
                await owner_page.locator("#direct-only").check()
            await owner_page.locator("#pair-code").fill(code)
            await (
                owner_page.locator("#account-status").get_by_text("配对成功").wait_for()
            )
            replay = await device.request.post(
                origin + "/api/pair", data={"code": code}, headers={"Origin": origin}
            )
            assert replay.status == 403
            if relay:
                await wait_expression(
                    owner_page,
                    "document.querySelector('#session-state').textContent.includes('仅直连模式')",
                    25,
                )
                assert sessions and sessions[-1]["relay"] == 0, sessions
                await owner_page.locator("#direct-only").uncheck()
                await button.click()
            await wait_expression(
                owner_page,
                "document.querySelector('#video').videoWidth===320 && !document.querySelector('#controls').disabled",
                30,
            )
            # Inspect the rendered page after its first frame, including the waiting overlay.
            await asyncio.wait_for(
                owner_page.locator("#video").evaluate(
                    "v => new Promise(done => v.requestVideoFrameCallback(() => done()))"
                ),
                timeout=5,
            )
            assert not await owner_page.locator("#screen-empty").is_visible()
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
            await owner_page.locator("#text").fill("测试中文✓")
            await owner_page.locator("#send-text").click()
            await wait_expression(
                device_page, "window.fixtureState().text==='测试中文✓'"
            )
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
            if relay:
                assert quality["fileMaxBps"] + quality["bitrate"] <= 3200000, quality
            revoked = await device.request.post(
                origin + "/api/device/revoke", headers=headers
            )
            assert revoked.ok
            await wait_expression(
                owner_page,
                "document.querySelector('#controls').disabled && !document.querySelector('#video').srcObject",
            )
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
                blocked_direct_only_without_relay=(True if relay else None),
                revocation_closed_media=True,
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
        help="Exercise fallback with a real loopback-only Pion TURN fixture",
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
    args = parser.parse_args()
    if args.pairing and (args.relay or args.relay_tcp):
        parser.error("Choose the pairing scenario or a relay scenario")
    asyncio.run(
        run(args.json, args.relay or args.relay_tcp, args.relay_tcp, args.pairing)
    )
