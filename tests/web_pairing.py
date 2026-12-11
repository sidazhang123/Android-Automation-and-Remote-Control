"""Browser behavior checks for --pairing in web_e2e.py. All profiles and SQLite data are temporary."""

import asyncio
import base64
import contextlib
import hashlib
import json
import re
import secrets
import sqlite3
import time
from pathlib import Path

import websockets

ROOT = Path(__file__).resolve().parents[1]
LIVE = "document.getElementById('video').videoWidth===320 && !document.getElementById('controls').disabled"


async def eventually(page, condition, timeout=15):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if await page.evaluate(condition):
            return
        await asyncio.sleep(0.08)
    raise AssertionError("UI condition timed out: " + condition)


async def browser_pid(context):
    devtools = await context.browser.new_browser_cdp_session()
    try:
        info = await devtools.send("SystemInfo.getProcessInfo")
        return next(p["id"] for p in info["processInfo"] if p["type"] == "browser")
    finally:
        await devtools.detach()


async def open_connection_settings(page):
    settings = page.locator("details#connection-settings")
    if not await settings.evaluate("el => el.open"):
        await settings.locator("summary").click()
    assert await page.locator("#pair-code").is_visible()


async def check_fresh_home(page):
    settings = page.locator("details#connection-settings")
    await settings.locator("summary").wait_for()
    assert not await settings.evaluate("el => el.open")
    assert not await page.locator("#pair-code").is_visible()
    assert not await page.locator("#relay-only").is_visible()
    assert not await page.locator(".workspace").is_visible()
    assert await page.evaluate("document.activeElement.id !== 'pair-code'")
    await page.locator("#activity-empty").wait_for()
    assert await page.locator("#activity-log li").count() == 0


async def check_scrollable_history(context, origin):
    # Isolate list updates from the real pairing and WebRTC clients in the other pages.
    page = await context.new_page()
    try:
        devices = [{"id": f"log-{i}", "name": f"日志测试机 {i}", "online": False} for i in range(24)]
        await page.route("**/api/devices", lambda route: route.fulfill(json={"devices": devices}))
        await page.goto(origin)
        buttons = page.locator("button[data-device-id]")
        await buttons.first.wait_for()
        for online in (True, False, True, False, True):
            for device in devices:
                device["online"] = online
            await page.locator("#refresh").click()
            await page.wait_for_function("expected => document.querySelector('button[data-device-id]').disabled !== expected", arg=online)
        log = page.locator("#activity-log")
        assert await log.locator("li").count() == 100, "长期打开的页面只保留最近 100 条记录"
        assert await log.evaluate("el => el.scrollHeight > el.clientHeight && getComputedStyle(el).overflowY === 'auto'")
        await log.focus()
        await log.press("Home")
        await eventually(page, "document.querySelector('#activity-log').scrollTop === 0")
        await log.press("PageDown")
        await eventually(page, "document.querySelector('#activity-log').scrollTop > 0")
    finally:
        await page.close()


async def verify_profiles(driver, browser, origin, enrollment, temp):
    device = await browser.new_context()
    phone = await device.new_page()

    async def register(name):
        r = await device.request.post(
            origin + "/api/device/register",
            data={"enrollmentToken": enrollment, "name": name},
        )
        assert r.ok
        return await r.json()

    main = await register("在线测试设备")
    offline = await register("离线测试设备")

    def bearer(d):
        return {"Authorization": "Bearer " + d["deviceToken"]}

    async def generate(d):
        r = await device.request.post(origin + "/api/device/pairing", headers=bearer(d))
        assert r.ok
        code = (await r.json())["code"]
        assert re.fullmatch(r"[0-9]{8}", code)
        return code

    await phone.route(
        "**/__fixture",
        lambda route: route.fulfill(
            content_type="text/html", body="<title>Test device</title>"
        ),
    )
    await phone.goto(origin + "/__fixture")
    profiles = []
    errors = []

    async def open_profile(name, mobile=False):
        context = await driver.chromium.launch_persistent_context(
            str(temp / ("profile-" + name)),
            channel="chrome",
            headless=True,
            viewport={"width": 375 if mobile else 1150, "height": 820},
            has_touch=mobile,
            is_mobile=mobile,
            args=[
                "--allow-loopback-in-peer-connection",
                "--disable-background-timer-throttling",
                "--disable-renderer-backgrounding",
                "--disable-backgrounding-occluded-windows",
            ],
        )
        profiles.append(context)
        page = context.pages[0]
        page.on("pageerror", lambda exc: errors.append(type(exc).__name__))
        await page.goto(origin)
        return context, page

    async def exchange(page, code, expected_status):
        # No submit click. The product's input handler must send exactly one request.
        await open_connection_settings(page)
        async with page.expect_response(
            lambda r: r.url == origin + "/api/pair" and r.request.method == "POST"
        ) as seen:
            await page.locator("#pair-code").fill(code)
        response = await seen.value
        assert response.status == expected_status
        if response.ok:
            await eventually(page, "!document.querySelector('#pair-code').value")
        return await response.json()

    async def assert_client_storage_safe(page):
        assert await page.evaluate("""()=>!document.cookie.includes('rc_browser=') &&
          Object.keys(localStorage).every(k=>k==='remote.relayOnly') && sessionStorage.length===0""")

    async with websockets.connect(
        origin.replace("http://", "ws://") + "/ws", extra_headers=bearer(main)
    ) as socket:

        async def send(m):
            await socket.send(json.dumps(m))

        await phone.expose_function("toCoordinator", send)
        await phone.evaluate(
            (ROOT / "tests/web_fixture.js").read_text(encoding="utf-8")
        )
        counts = {"session": 0, "end": 0}

        async def bridge():
            async for text in socket:
                m = json.loads(text)
                if m["type"] in counts:
                    counts[m["type"]] += 1
                await phone.evaluate("m=>window.fromCoordinator(m)", m)

        reader = asyncio.create_task(bridge())
        try:
            a, pa = await open_profile("a")
            await check_fresh_home(pa)
            po = await exchange(pa, await generate(offline), 200)
            assert po["deviceId"] == offline["deviceId"]
            await eventually(
                pa,
                "document.querySelector('#account-status').textContent.includes('离线')",
            )
            log = pa.locator("#activity-log li")
            paired = log.filter(has_text="配对成功")
            await paired.first.wait_for()
            assert not await pa.locator("#activity-empty").is_visible()
            assert await paired.first.locator("time").evaluate("el => Boolean(el.dateTime && el.textContent.trim())")
            await pa.locator("#connection-settings > summary").click()
            assert not await pa.locator("#pair-code").is_visible() and await paired.first.is_visible()
            assert counts["session"] == 0
            # 离线时只登记唤醒；取消、刷新和设备上线均不得自行建立远控会话。
            unknown_action = pa.get_by_role("button", name="尝试登记 离线测试设备")
            standby_action = pa.get_by_role("button", name="登记唤醒 离线测试设备")
            row_button = pa.locator('button[data-device-id="' + offline["deviceId"] + '"]')
            cancel = pa.get_by_role("button", name="取消唤醒 离线测试设备")
            check_url = origin + "/api/device/wake-check"
            assert await row_button.is_disabled() and "离线" in await row_button.inner_text()
            await unknown_action.click()
            await cancel.wait_for()
            assert "离线" in await row_button.inner_text(), "登记请求本身不能证明设备仍可唤醒"
            await pa.reload()
            assert await paired.count() == 0
            await cancel.click()
            await unknown_action.wait_for()
            result = await device.request.post(check_url, headers=bearer(offline), data={})
            assert result.ok and (await result.json())["pending"] is False
            await pa.locator("#refresh").click()
            await standby_action.wait_for()
            assert await row_button.is_disabled() and "可唤醒" in await row_button.inner_text()
            await standby_action.click()
            await cancel.wait_for()
            for _ in range(2):
                result = await device.request.post(check_url, headers=bearer(offline), data={})
                assert result.ok and (await result.json())["pending"] is True
            async with websockets.connect(origin.replace("http://", "ws://") + "/ws",
                                          extra_headers=bearer(offline)):
                await pa.locator("#refresh").click()
                await eventually(pa, "document.querySelector('#wake-status').textContent.includes('已上线')")
                assert await row_button.is_enabled() and "可连接" in await row_button.inner_text()
                became_ready = log.filter(has_text="离线测试设备").filter(has_text="可连接")
                await became_ready.first.wait_for()
                changes = await became_ready.count()
                async with pa.expect_response(lambda r: r.url == origin + "/api/devices"):
                    await pa.locator("#refresh").click()
                await pa.evaluate("() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))")
                assert await became_ready.count() == changes, "相同设备状态刷新不应产生重复活动"
                assert not await pa.evaluate("document.body.classList.contains('active')")
                result = await device.request.post(check_url, headers=bearer(offline), data={})
                assert result.ok and (await result.json())["pending"] is False
            assert counts["session"] == 0
            await pa.locator("#refresh").click()
            await unknown_action.wait_for()
            assert "离线" in await row_button.inner_text(), "连接意外断开后不应沿用之前的待机记录"
            short = await generate(main)
            pa_posts = []
            pa.on(
                "request",
                lambda r: pa_posts.append(True)
                if r.url == origin + "/api/pair" and r.method == "POST"
                else None,
            )
            fullwidth = "".join(chr(ord(c) + 0xFEE0) for c in short)
            reply = await exchange(pa, fullwidth[:4] + "-" + fullwidth[4:], 200)
            assert reply["deviceId"] == main["deviceId"]
            await eventually(pa, LIVE, 25)
            assert len(pa_posts) == 1 and counts["session"] == 1
            assert await pa.locator("button[data-device-id]").count() == 2
            assert await pa.locator("#active-device").inner_text() == "在线测试设备"
            await assert_client_storage_safe(pa)
            a_pid = await browser_pid(a)
            b, pb = await open_profile("b", True)
            await check_fresh_home(pb)
            await open_connection_settings(pb)
            await eventually(pb, "document.activeElement.id === 'pair-code'")
            assert (
                await pb.locator("#pair-code").get_attribute("inputmode") == "numeric"
            )
            assert await pb.evaluate(
                "document.documentElement.scrollWidth===window.innerWidth"
            )
            assert await browser_pid(b) != a_pid
            await pb.route("**/api/devices", lambda r: r.abort(), times=1)
            await pb.reload()
            retry = pb.get_by_role("button", name="重试")
            await retry.wait_for()
            assert "请检查网络" in await pb.locator(".fetch-error").inner_text()
            await retry.focus()
            await retry.press("Enter")
            await retry.wait_for(state="hidden")
            await pb.route("**/api/pair", lambda r: r.abort(), times=1)
            await open_connection_settings(pb)
            await pb.locator("#pair-code").fill(short)
            await eventually(
                pb,
                "document.querySelector('#account-status').textContent.includes('请检查网络')",
            )
            async with pb.expect_response(
                lambda r: r.url == origin + "/api/pair"
            ) as retried:
                await pb.locator("#pair-code").press("Enter")
            response = await retried.value
            assert response.status == 403
            assert (await response.json())["error"] == "invalid_or_expired_code"
            stale = await generate(main)
            valid = await generate(main)
            assert (await exchange(pb, stale, 403))[
                "error"
            ] == "invalid_or_expired_code"
            await exchange(pb, valid, 200)
            await eventually(
                pb,
                "document.getElementById('session-state').textContent.includes('另一个会话')",
            )
            assert await pa.evaluate(LIVE) and counts["session"] == 1
            await assert_client_storage_safe(pb)
            # Closing a persistent context shuts down its entire Chrome process and flushes the profile.
            await a.close()
            profiles.remove(a)
            deadline = time.monotonic() + 10
            while counts["end"] < 1 and time.monotonic() < deadline:
                await asyncio.sleep(0.05)
            assert counts["end"] == 1
            await pb.locator("button[data-device-id]").click()
            await eventually(pb, LIVE, 20)
            assert counts["session"] == 2
            a, pa = await open_profile("a")
            assert a_pid != await browser_pid(a)
            await eventually(
                pa, "document.querySelectorAll('button[data-device-id]').length===2"
            )
            await assert_client_storage_safe(pa)
            restored = await a.request.get(origin + "/api/devices")
            assert restored.ok and {
                d["id"] for d in (await restored.json())["devices"]
            } == {main["deviceId"], offline["deviceId"]}
            cookies = await a.cookies(origin)
            assert any(
                c["name"] == "rc_browser"
                and c["httpOnly"]
                and c["expires"] > time.time()
                for c in cookies
            )
            await pb.locator("#open-tools").click()
            await pb.locator("#mobile-tools #disconnect").click()
            await pa.locator("button[data-device-id]:enabled").click()
            await eventually(pa, LIVE, 20)
            assert counts["session"] == 3
            revoked = await device.request.post(
                origin + "/api/device/revoke", headers=bearer(main)
            )
            assert revoked.ok
            await eventually(
                pa,
                "document.getElementById('controls').disabled && !document.getElementById('video').srcObject",
            )
            await eventually(
                pa,
                "document.querySelector('#account-status').textContent.includes('重新配对')",
            )
            await pa.locator("#refresh").click()
            await eventually(
                pa,
                "document.querySelectorAll('button[data-device-id]').length===1 && document.querySelector('button[data-device-id]').disabled",
            )
            await pb.reload()
            await eventually(pb, "document.querySelector('.workspace').hidden")
            assert not await pb.locator("#connection-settings").evaluate("el => el.open")
            assert await pb.locator("button[data-device-id]").count() == 0
            # Seed exactly one legacy-shaped, unexpired record in this test's isolated pre-upgrade table.
            legacy = (
                base64.b32encode(secrets.token_bytes(8)).decode("ascii").rstrip("=")
            )
            with contextlib.closing(sqlite3.connect(temp / "state.sqlite")) as db:
                db.execute(
                    "INSERT INTO pairing(code,device,exp) VALUES(?,?,?)",
                    (
                        hashlib.sha256(legacy.encode()).digest(),
                        main["deviceId"],
                        int(time.time()) + 90,
                    ),
                )
                db.commit()
            await open_connection_settings(pb)
            await pb.locator("#pair-format").click()
            assert await pb.locator("#pair-code").get_attribute("inputmode") == "text"
            old = await exchange(pb, legacy.lower(), 200)
            assert old["deviceId"] == main["deviceId"]
            await eventually(pb, LIVE, 20)
            assert counts["session"] == 4
            assert not errors and not await phone.evaluate("window.fixtureErrors")
            await check_scrollable_history(a, origin)
            return {
                "scope": "two isolated persistent Chrome profiles, real local Go service, synthetic Chrome device",
                "connection_settings_initially_collapsed": True,
                "empty_workspace_hidden": True,
                "short_code_digits": 8,
                "auto_connect_without_submit_or_device_click": True,
                "multiple_devices_target_verified": True,
                "offline_pair_retained": True,
                "three_availability_states_verified": True,
                "pairing_and_availability_logged_with_time": True,
                "refresh_deduplicated_and_reload_clears_history": True,
                "activity_history_bounded_and_keyboard_scrollable": True,
                "wide_digit_and_separator_input": True,
                "consumed_or_rotated_code_rejected": True,
                "mobile_numeric_entry": True,
                "device_list_network_error_keyboard_retry": True,
                "pairing_network_error_keyboard_retry": True,
                "second_browser_authorized_while_busy": True,
                "concurrent_sessions_per_device": 1,
                "second_browser_connected_after_release": True,
                "new_chrome_process_same_profile_restored_grants": True,
                "cookie_http_only_persistent": True,
                "no_pair_code_or_token_in_web_storage": True,
                "revoke_closed_media_and_removed_grant_from_both_profiles": True,
                "unrelated_device_grant_preserved": True,
                "old_13_character_code_connected": True,
                "media_sessions_observed": counts["session"],
                "uncaught_page_errors": 0,
            }
        finally:
            for profile in profiles:
                await profile.close()
            await socket.close()
            with contextlib.suppress(asyncio.CancelledError):
                reader.cancel()
                await reader
