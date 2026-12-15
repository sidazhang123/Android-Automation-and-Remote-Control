"""自动化控制台回环测试。临时协调服务、Chrome 上下文和合成手机，不接触真实设备。"""
import asyncio
import base64
import contextlib
import json
import time
from pathlib import Path

import websockets
from web_pairing import LIVE, eventually


DEVICE = "自动化测试机"
LINK = "#devices .automation-link"
RUNS = "#activity-log button.activity-run"


async def check_layout(page, selector):
    """按实际渲染位置检查入口与文字居中，设备入口还须独占一行、有足够触摸高度。"""
    button = page.locator(selector)
    await button.wait_for()
    bounds = await button.evaluate("""button => {
        const b = button.getBoundingClientRect();
        const range = document.createRange();
        range.selectNodeContents(button);
        const label = range.getBoundingClientRect();
        const row = button.closest('.device-row');
        const parent = (row || button.parentElement).getBoundingClientRect();
        const center = r => (r.left + r.right) / 2;
        return {
            height: b.height,
            labelOffset: Math.abs(center(b) - center(label)),
            offset: Math.abs(center(b) - center(parent)),
            fits: b.left >= 0 && b.right <= innerWidth && button.scrollWidth <= button.clientWidth + 1,
            ownRow: row && [...row.children].every(child => {
                if (child.contains(button)) return true;
                const other = child.getBoundingClientRect();
                return !other.height || other.bottom <= b.top + 1 || other.top >= b.bottom - 1;
            })
        };
    }""")
    assert bounds["fits"] and bounds["labelOffset"] <= 3, (selector, bounds)
    if selector == LINK:
        assert bounds["height"] >= 50 and bounds["offset"] <= 2 and bounds["ownRow"], bounds


async def check_summaries(page, module, *events):
    """按完成时刻逐条对照合成终态，防止轮询重复追加或把中间进度当作结果。"""
    buttons = page.locator(RUNS)
    await buttons.nth(len(events) - 1).wait_for(timeout=10000)
    rows = await buttons.evaluate_all("""buttons => buttons.map(button => ({
        text: button.innerText,
        at: Date.parse(button.closest('li').querySelector('time').dateTime),
        fits: button.scrollWidth <= button.clientWidth + 1
    }))""")
    assert len(rows) == len(events), rows
    for row, event in zip(rows, events):
        status = {"success": "已完成", "cancelled": "已停止"}[event["state"]]
        assert all(part in row["text"] for part in (DEVICE, module["name"], status, event["text"])), row
        assert row["at"] == event["at"] and row["fits"], row


async def refresh_devices(page):
    """等待刷新完成标记改变，不依赖固定睡眠或自动轮询间隔。"""
    before = await page.locator("#devices-checked").get_attribute("datetime")
    await page.locator("#refresh").click()
    await page.wait_for_function("old => document.getElementById('devices-checked').dateTime !== old", arg=before)


async def open_summary(page, event, other, *, keyboard=False):
    """通过键盘或点击直达指定实例的详情，核对相同模块的另一轮记录没有混入。"""
    button = page.locator(RUNS).filter(has_text=event["text"])
    if keyboard:
        await button.focus()
        assert await button.evaluate("el => document.activeElement === el")
        await button.press("Enter")
    else:
        await button.click()
    detail = page.locator("#automation-panel[open] #automation-detail")
    await detail.wait_for()
    events = detail.locator("#automation-events")
    await events.get_by_text(event["text"], exact=True).wait_for()
    assert other["text"] not in await events.inner_text()
    assert not await page.locator("#automation-history").is_visible()


async def verify_automation(browser, origin, enrollment):
    """覆盖手机与桌面入口、活动日志直达、待机领取、视频中停止、离线图文和撤权。"""
    phone = await browser.new_context()
    control = await browser.new_context(viewport={"width": 375, "height": 812}, is_mobile=True, has_touch=True)
    desktop = None
    page = await control.new_page()
    errors = []
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    p = await phone.new_page()
    await p.goto(origin)
    info = await (await phone.request.post(origin+"/api/device/register", data={
        "enrollmentToken": enrollment, "name": DEVICE})).json()
    auth = {"Authorization": "Bearer "+info["deviceToken"]}

    async def post(endpoint, **data):
        """以合成手机身份发送与 App 一致的 JSON。"""
        res = await phone.request.post(origin+"/api/device/"+endpoint, headers=auth, data=data)
        assert res.ok, (endpoint, res.status, await res.text())
        return await res.json()

    module = {"id": "interaction-demo", "name": "本机交互测试", "description": "测试设备只展示合成画面"}
    async def sync(events=None, acks=None):
        """上传事件并读取已领取命令。"""
        reply = await post("automation/sync", enabled=True, modules=[module], events=events or [], acks=acks or [])
        return reply["commands"]

    try:
        await sync()
        await post("wake-check?batteryPercent=73", standby="enter", revision=1)
        code=(await post("pairing"))["code"]
        res=await control.request.post(origin+"/api/pair",headers={"Origin":origin},data={"code":code})
        assert res.ok
        await page.goto(origin)
        await check_layout(page, LINK)
        report = page.locator("#devices .device-detail")
        assert "最近待机报告" in await report.inner_text() and "电量 73%" in await report.inner_text()
        await page.locator(LINK).click()
        await page.locator("#automation-start").click()
        await page.locator("#automation-orders button").get_by_text("撤销").click()
        await eventually(page, "!document.querySelector('#automation-orders').children.length")
        assert await sync() == []
        await page.locator("#automation-start").click()
        await eventually(page, "document.querySelector('#automation-orders').textContent.includes('等待领取')")
        assert (await post("wake-check?standby=check&revision=2&batteryPercent=72"))["automationPending"]
        task, = await sync()
        assert task["moduleId"] == module["id"]
        await page.locator("#automation-close").click()
        def event(run, seq, state, text):
            """生成有序事件，模拟真实设备的运行编号。"""
            return dict(runId=run,moduleId=module["id"],source="web",seq=seq,at=int(time.time()*1000),
                        state=state,text=text,progress=40)
        # 文案刻意区别于状态标签，确保日志确实呈现设备提交的结果。
        first = event(task["runId"],1,"success","待机画面校验通过")
        await sync([first],[task["id"]])
        await p.expose_function("toCoordinator", lambda m: ws.send(json.dumps(m)))
        await p.evaluate((Path(__file__).parent/"web_fixture.js").read_text(encoding="utf-8"))
        async with websockets.connect(origin.replace("http:", "ws:")+"/ws?standbyRevision=3",extra_headers=auth) as ws:
            notices=asyncio.Queue()
            async def bridge():
                """分离任务提示和真实 WebRTC 信令。"""
                async for raw in ws:
                    m=json.loads(raw)
                    if m["type"]=="automation-pending":
                        await notices.put(True)
                    else:
                        await p.evaluate("m=>window.fromCoordinator(m)",m)
            reader=asyncio.create_task(bridge())
            try:
                await page.reload()
                await check_summaries(page, module, first)
                await check_layout(page, LINK)
                assert "电量 72%" in await report.inner_text() and "已连上" in await report.inner_text()
                await page.locator("[data-device-id]").click()
                await eventually(page,LIVE)
                await page.locator("#open-tools").click()
                await check_layout(page, "#automation-open")
                await page.locator("#automation-open").click()
                await page.locator("#automation-start").click()
                await asyncio.wait_for(notices.get(),6)
                cmd, = await sync()
                await page.locator("#automation-close").click()
                await page.locator("#close-tools").click()
                run=cmd["runId"]
                await sync([event(run,2,"running","进行中")],[cmd["id"]])
                await page.locator("#automation-stop").click(timeout=8000)
                await asyncio.wait_for(notices.get(),6)
                stop,=await sync()
                assert stop["runId"]==run and stop["action"]=="stop"
                shot = await p.screenshot(type="jpeg",clip={"x":0,"y":0,"width":128,"height":48})
                image = dict(event(run,3,"running","合成图片"),image=base64.b64encode(shot).decode())
                second = event(run,4,"cancelled","用户中止了交互测试")
                await sync([image, second],[stop["id"]])
                await page.locator("#automation-stop").wait_for(state="hidden",timeout=8000)
                assert await page.evaluate(LIVE)
                await page.locator("#open-tools").click()
                await page.locator("#disconnect").click()
            finally:
                reader.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await reader
        await refresh_devices(page)
        await check_summaries(page, module, first, second)
        await open_summary(page, first, second, keyboard=True)
        assert await page.locator("#automation-events img").count() == 0
        await page.locator("#automation-back").click()
        await page.locator("#automation-history").wait_for()
        await page.locator("#automation-close").click()
        await refresh_devices(page)
        await check_summaries(page, module, first, second)

        # 独立桌面上下文复用合成设备的临时配对，避免仅放大手机窗口仍命中触屏布局。
        desktop = await browser.new_context(viewport={"width":1280,"height":800},
                                            storage_state=await control.storage_state())
        page = await desktop.new_page()
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        await page.goto(origin)
        await check_layout(page, LINK)
        await check_summaries(page, module, first, second)
        await page.locator(LINK).click()
        await page.locator(".automation-run").first.click()
        assert await page.locator("#automation-start").is_disabled()
        await page.locator(".automation-preview").wait_for()
        await page.locator("#automation-close").click()
        await open_summary(page, second, first)
        await page.locator(".automation-preview").click()
        await eventually(page,"document.querySelector('#automation-image img').naturalWidth===128")
        await post("revoke")
        await page.locator("#automation-panel").wait_for(state="hidden",timeout=11000)
        assert not await page.locator("#automation-image").is_visible()
        await page.locator("#refresh").click()
        await page.locator(LINK).wait_for(state="detached",timeout=10000)
        await page.locator(RUNS).first.wait_for(state="detached",timeout=10000)
        log_text = await page.locator("#activity-log").text_content()
        assert first["text"] not in log_text and second["text"] not in log_text
        assert not errors,errors
        return {"standby_cancel_start":True,"stop_during_video":True,"offline_image":True,"revocation":True,
                "centered_buttons":True,"activity_backfill":True,"activity_dedupe":True,"activity_detail":True}
    finally:
        if desktop:
            await desktop.close()
        await control.close()
        await phone.close()
