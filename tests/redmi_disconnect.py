"""Verify five-minute reconnection and wake registration on a paired public test device."""

import argparse
import json
import re
import time
from pathlib import Path

from playwright.sync_api import sync_playwright

from redmi_marker import ReadOnlyPhone, Stop, open_connection_settings, wait_until
from redmi_text import prepare, require_public_origin
from standby import WAKE_HOOK, filter_storage, request_sleeping_device, standby_endpoint


def display_state(phone):
    display = phone.shell("dumpsys display | grep -m1 'mScreenState='")
    match = re.search(r"\bmScreenState=(ON|OFF|DOZE(?:_SUSPEND)?)\b", display)
    if not match:
        raise Stop("physical_screen_state_unavailable")
    return match[1]


def keyguard_showing(phone):
    policy = phone.shell("dumpsys window policy | grep -m1 -E '^[[:space:]]*showing=(true|false)'")
    value = re.search(r"\bshowing=(true|false)\b", policy)
    if not value:
        raise Stop("keyguard_state_unavailable")
    return value[1] == "true"


def require_project_screen(phone):
    window = phone.shell("dumpsys activity activities | grep -m1 -E 'topResumedActivity=|mResumedActivity:' | "
                         "grep -Eq 'dev[.]lowlatency[.]remote/(dev[.]lowlatency[.]remote)?[.](MainActivity|TestActivity)' "
                         "&& echo project || echo other")
    if window != "project":
        raise Stop("foreground_is_not_project_ui")


def open_session(context, endpoint, phone, sleeping=False):
    page = context.new_page()
    try:
        prepare(page)
        page.add_init_script(WAKE_HOOK)
        page.goto(endpoint + "/", wait_until="domcontentloaded", timeout=15000)
        device = page.locator("button[data-device-id]")
        device.first.wait_for(timeout=10000)
        if device.count() != 1:
            raise Stop("expected_one_test_device")
        registered = request_sleeping_device(device.first, 10000)
        if sleeping and not registered:
            raise Stop("deep_standby_was_not_observed")
        open_connection_settings(page)
        page.locator("#relay-only").check()
        device.first.click(timeout=900000 if registered else 10000)
        wait_until(page, "Boolean(window.__standbyProbe().ack)", 55)
        require_project_screen(phone)
        if not page.evaluate("()=>window.__textUsesPublicRelay()"):
            raise Stop("public_turn_tls_not_selected")
        probe = page.evaluate("()=>window.__standbyProbe()")
        if probe["requests"] != 1:
            raise Stop("unexpected_automatic_retry")
        dimensions = page.locator("#video").evaluate("""el => {
            const r=el.getBoundingClientRect(), store=window.visualViewport;
            return [r.width, r.height, store?.width || innerWidth, store?.height || innerHeight];
        }""")
        if abs(dimensions[0]-dimensions[2]) > 2 or abs(dimensions[1]-dimensions[3]) > 2:
            raise Stop("mobile_video_not_filling_viewport")
        result = {"first_frame_s": round((probe["frame"]-probe["clicked"])/1000, 2),
                  "control_ack_s": round((probe["ack"]-probe["clicked"])/1000, 2),
            "public_turn_tls": True, "wake_registration_needed": registered,
            "viewport_px": [round(x) for x in dimensions[:2]]}
        return page, result
    except Exception:
        page.close()
        raise


def disconnect(page):
    page.locator("#open-tools").click(timeout=4000)
    if not page.locator("#mobile-tools").is_visible():
        raise Stop("tools_dialog_not_open")
    start = time.monotonic()
    page.locator("#disconnect").click(timeout=4000)
    wait_until(page, "!document.body.classList.contains('active')", 3)
    page.close()
    return start


def run(context, endpoint, phone):
    require_project_screen(phone)
    page, initial = open_session(context, endpoint, phone)
    first_end = disconnect(page)
    time.sleep(6)
    if display_state(phone) != "ON":
        raise Stop("screen_off_during_grace")
    page, fast = open_session(context, endpoint, phone)
    time.sleep(max(0, first_end + 302 - time.monotonic()))
    if display_state(phone) != "ON" or not page.evaluate("()=>window.__textUsesPublicRelay()"):
        raise Stop("stale_timer_interrupted_reconnect")
    last_end = disconnect(page)
    last_on = None
    time.sleep(max(0, last_end + 295 - time.monotonic()))
    while time.monotonic() - last_end < 318:
        state = display_state(phone)
        age = time.monotonic() - last_end
        if state == "OFF":
            break
        last_on = round(age, 2)
        time.sleep(0.6)
    else:
        raise Stop("physical_display_did_not_turn_off")
    if age < 298 or not keyguard_showing(phone):
        raise Stop("premature_sleep_or_keyguard_not_shown")
    until = time.monotonic() + 15
    while time.monotonic() < until:
        presence = context.request.get(endpoint+"/api/devices").json().get("devices", [])
        if len(presence) == 1 and presence[0].get("online") is False:
            break
        time.sleep(0.5)
    else:
        raise Stop("signaling_still_online_after_lock")
    page, wake = open_session(context, endpoint, phone, sleeping=True)
    if display_state(phone) != "ON" or keyguard_showing(phone):
        raise Stop("device_not_awake_and_unlocked")
    disconnect(page)
    return {"initial":initial, "short_reconnect":fast, "active_past_old_deadline":True,
            "last_seen_on_s":last_on, "first_seen_off_s":round(age,2), "system_keyguard_shown":True,
            "signaling_closed_while_screen_off":True, "wake_after_lock":wake}


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--origin", type=standby_endpoint, required=True)
    args.add_argument("--state", type=Path, required=True)
    args.add_argument("--serial")
    options = args.parse_args()
    require_public_origin(options.origin)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="chrome", headless=True)
        try:
            state = filter_storage(options.state, options.origin)
            context = browser.new_context(storage_state=state, viewport={"width": 390, "height": 844},
                                          is_mobile=True, has_touch=True, accept_downloads=False)
            result = run(context, options.origin, ReadOnlyPhone(options.serial))
        finally:
            browser.close()
    print(json.dumps(result))


if __name__ == "__main__":
    main()
