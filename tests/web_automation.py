"""自动化控制台回环测试。临时协调服务、Chrome 上下文和合成手机，不接触真实设备。"""
import asyncio
import base64
import contextlib
import json
import time
from pathlib import Path

import websockets
from web_pairing import LIVE, eventually


async def verify_automation(browser, origin, enrollment):
    """覆盖可唤醒领取、远控中启动和停止、断开后离线图文、失效授权。"""
    phone = await browser.new_context()
    control = await browser.new_context(viewport={"width": 375, "height": 812}, is_mobile=True, has_touch=True)
    page = await control.new_page()
    errors = []
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    p = await phone.new_page()
    await p.goto(origin)
    info = await (await phone.request.post(origin+"/api/device/register", data={
        "enrollmentToken": enrollment, "name": "自动化测试机"})).json()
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
        await post("wake-check", standby="enter", revision=1)
        code=(await post("pairing"))["code"]
        res=await control.request.post(origin+"/api/pair",headers={"Origin":origin},data={"code":code})
        assert res.ok
        await page.goto(origin)
        await page.locator(".automation-link").click()
        await page.locator("#automation-start").click()
        await page.locator("#automation-orders button").get_by_text("撤销").click()
        await eventually(page, "!document.querySelector('#automation-orders').children.length")
        assert await sync() == []
        await page.locator("#automation-start").click()
        await eventually(page, "document.querySelector('#automation-orders').textContent.includes('等待领取')")
        assert (await post("wake-check",standby="check",revision=2))["automationPending"]
        task, = await sync()
        assert task["moduleId"] == module["id"]
        await page.locator("#automation-close").click()
        def event(run, seq, state, text):
            """生成有序事件，模拟真实设备的运行编号。"""
            return dict(runId=run,moduleId=module["id"],source="web",seq=seq,at=int(time.time()*1000),
                        state=state,text=text,progress=40)
        await sync([event(task["runId"],1,"success","待机启动已完成")],[task["id"]])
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
                await page.locator("[data-device-id]").click()
                await eventually(page,LIVE)
                await page.locator("#open-tools").click()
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
                await sync([dict(event(run,3,"running","合成图片"),image=base64.b64encode(shot).decode()),
                            event(run,4,"cancelled","已停止")],[stop["id"]])
                await page.locator("#automation-stop").wait_for(state="hidden",timeout=8000)
                assert await page.evaluate(LIVE)
                await page.locator("#open-tools").click()
                await page.locator("#disconnect").click()
            finally:
                reader.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await reader
        await page.set_viewport_size({"width":1280,"height":800})
        await page.reload()
        await page.locator(".automation-link").click()
        await page.locator(".automation-run").first.click()
        assert await page.locator("#automation-start").is_disabled()
        await page.locator(".automation-preview").click()
        await eventually(page,"document.querySelector('#automation-image img').naturalWidth===128")
        await post("revoke")
        await page.locator("#automation-panel").wait_for(state="hidden",timeout=11000)
        assert not await page.locator("#automation-image").is_visible()
        assert not errors,errors
        return {"standby_cancel_start":True,"stop_during_video":True,"offline_image":True,"revocation":True}
    finally:
        await control.close()
        await phone.close()
