"""回环联测。使用本轮已经配对的临时浏览器，限定测试包在前台，不保存媒体或键盘输入。"""
from getpass import getpass
import json
import os
from pathlib import Path
import subprocess
import time
from playwright.sync_api import sync_playwright

ORIGIN = "https://127.0.0.1:19867"
LAB = Path(os.environ["RC_PHONE_WORK"])


def verify_foreground():
    """只允许测试页进入远控，检查失败时停止测试。"""
    window = subprocess.check_output(["adb","shell","dumpsys","window"],encoding="utf-8", errors="replace")
    if not any("mCurrentFocus=" in row and "dev.lowlatency.rclab.PhoneLab" in row for row in window.splitlines()):
        raise RuntimeError("请先让独立测试页处于前台")


def wait(condition, timeout=12):
    """按可观察条件等待，超时明确失败，保留页面的 CSP。"""
    end = time.monotonic()+timeout
    while time.monotonic()<end:
        if condition():
            return
        time.sleep(0.15)
    raise TimeoutError("未达到预期页面状态")


def live_test(page):
    """确认网页读图、真机视频、并行启动及只停止自动化，最后退出远控。"""
    page.goto(ORIGIN)
    page.locator(".automation-link").click()
    page.locator(".automation-run").filter(has_text="本机交互测试").first.click()
    page.locator(".automation-preview").first.click()
    image=page.locator("#automation-image img")
    wait(lambda:image.evaluate("e=>e.naturalWidth>0"))
    result={"image":image.evaluate("e=>[e.naturalWidth,e.naturalHeight]"),
            "events":page.locator("#automation-events li").count()}
    page.locator("#automation-image-close").click()
    page.locator("#automation-close").click()
    verify_foreground()
    start=time.monotonic()
    page.locator("[data-device-id]").click()
    try:
        video=page.locator("#video")
        controls=page.locator("#controls")
        wait(lambda:controls.is_enabled() and video.evaluate("e=>e.videoWidth>0"),35)
        result.update(connected_ms=round(1000*(time.monotonic()-start)),
                      frame=video.evaluate("e=>[e.videoWidth,e.videoHeight]"))
        page.locator("#automation-open").click()
        page.locator("#automation-module").select_option("lab-follow")
        page.locator("#automation-start").click()
        page.locator("#automation-close").click()
        stop=page.locator("#automation-stop")
        stop.wait_for(state="visible")
        before=video.evaluate("e=>e.getVideoPlaybackQuality().totalVideoFrames")
        stop.click()
        stop.wait_for(state="hidden")
        wait(lambda:controls.is_enabled() and video.evaluate("e=>e.getVideoPlaybackQuality().totalVideoFrames")>before)
        result.update(route=page.locator("#route").text_content(),continued=True)
        page.locator("#automation-open").click()
        row=page.locator(".automation-run").filter(has_text="跟随验证").first
        wait(lambda:"已停止" in row.text_content())
        result["stopped"]=True
        page.locator("#automation-close").click()
        return result
    finally:
        if page.locator("#disconnect").is_visible():
            page.locator("#disconnect").click()


def paired_cookies(context):
    """当前会话只使用本地测试设备的短码，已有隔离测试 Cookie 时复用它。"""
    saved=LAB/"owner.json"
    if saved.is_file():
        cookies=json.loads(saved.read_text(encoding="utf-8"))
        context.add_cookies([dict(name=k,value=v,url=ORIGIN,httpOnly=True,secure=True,sameSite="Strict")
                             for k,v in cookies.items()])
        return
    code=getpass("输入测试包在本轮联测中生成的八位配对码 ").strip()
    if not (code.isascii() and code.isdigit() and len(code)==8):
        raise ValueError("测试配对码格式错误")
    reply=context.request.post(ORIGIN+"/api/pair",data={"code":code},headers={"Origin":ORIGIN})
    if not reply.ok:
        raise RuntimeError("测试短码失效，请检查本轮测试设备")


def main():
    """不复用用户 Chrome 的登录资料，只加载本轮临时会话。"""
    with sync_playwright() as manager:
        chrome=manager.chromium.launch(channel="chrome",headless=True,
                args=["--allow-insecure-localhost","--allow-loopback-in-peer-connection"])
        try:
            context=chrome.new_context(viewport={"width":1280,"height":860})
            paired_cookies(context)
            page=context.new_page()
            page.set_default_timeout(10000)
            result=live_test(page)
            print(json.dumps(result,ensure_ascii=False))
            (LAB/"live.json").write_text(json.dumps(result,ensure_ascii=False),encoding="utf-8")
        finally:
            chrome.close()


if __name__ == "__main__":
    main()
