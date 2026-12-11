"""Read coordinator presence without contacting the handset. Make one final Chrome wake attempt."""

import argparse
import json
import math
import os
import re
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from redmi_marker import OBSERVE_RTC, Stop, origin, read_pairing_code


def utc():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def presence_summary(samples, elapsed, duration, interval):
    """Samples describe server-side presence; gaps and failed reads never count as online."""
    gaps = [b[0] - a[0] for a, b in zip(samples, samples[1:])]
    if samples:
        gaps.extend([samples[0][0], elapsed - samples[-1][0]])
    longest = max(gaps, default=elapsed)
    complete = len(samples) >= 2 and elapsed >= duration and longest <= interval * 2 + 5
    counts = {
        s: sum(value == s for _, value in samples)
        for s in ("online", "offline", "unknown")
    }
    if counts["offline"]:
        state = "offline_observed"
    elif not complete or counts["unknown"] or not counts["online"]:
        state = "inconclusive"
    else:
        state = "online_at_all_samples"
    return dict(
        sampled_presence=state,
        sample_counts=counts,
        coverage_complete=complete,
        max_sample_gap_s=round(longest, 2),
        observed_s=round(elapsed, 2),
    )


def sample_interval(
    fetch, duration, interval, emit, clock=time.monotonic, sleep=time.sleep
):
    start = clock()
    rows = []
    while True:
        value = fetch()
        elapsed = clock() - start
        rows.append((elapsed, value))
        emit("presence", offset_s=round(elapsed, 2), state=value)
        if elapsed >= duration:
            return presence_summary(rows, elapsed, duration, interval)
        sleep(min(interval, duration - elapsed))


def filter_storage(path, endpoint):
    """Only bring this server's cookie into a fresh context; no origin data or unrelated cookies."""
    try:
        data = json.loads(path.read_text(encoding="utf-8-sig"))
        host = urlsplit(endpoint).hostname
        portal = urlsplit(endpoint).path.rstrip("/") == "/new_rc"
        names = {"rc_browser", "rc_portal"} if portal else {"rc_browser"}
        cookies = [
            c
            for c in data["cookies"]
            if c["name"] in names
            and c.get("domain", "").lstrip(".").lower() == host
            and c.get("path") == ("/new_rc/" if portal else "/")
        ]
        if len(cookies) != len(names) or {c["name"] for c in cookies} != names:
            raise ValueError()
        return {"cookies": cookies, "origins": []}
    except (OSError, UnicodeError, ValueError, TypeError, KeyError):
        raise Stop("invalid_dedicated_storage_state") from None


def api(ctx, endpoint, path, body=None):
    parts = urlsplit(endpoint)
    kwargs = dict(headers={"Origin": f"{parts.scheme}://{parts.netloc}"}, max_redirects=0, timeout=5000)
    response = (
        ctx.request.get(endpoint + path, **kwargs)
        if body is None
        else ctx.request.post(endpoint + path, data=body, **kwargs)
    )
    try:
        return response.status, response.json() if response.ok else {}
    finally:
        response.dispose()


def list_devices(ctx, endpoint):
    status, result = api(ctx, endpoint, "/api/devices")
    if status != 200 or not isinstance(result.get("devices"), list):
        raise Stop("coordinator_or_grant_unavailable")
    return result["devices"]


def server_presence(ctx, endpoint, device_id):
    try:
        matches = [
            item for item in list_devices(ctx, endpoint) if item.get("id") == device_id
        ]
        if len(matches) != 1 or not isinstance(matches[0].get("online"), bool):
            return "unknown"
        return "online" if matches[0]["online"] else "offline"
    except Exception:
        return "unknown"


# Record presentation times on the observer's clock. Do not read frame pixels.
# Echo probe reuses the previous accepted-format video profile and adds a unique correlation id.
WAKE_HOOK = r"""(() => {
  const v=()=>document.getElementById('video');
  const state=window.__standby={clicked:null,frame:null,ack:null,requests:0,probe:false};
  let control,quality;
  const id=crypto.randomUUID(),wsSend=WebSocket.prototype.send,send=RTCDataChannel.prototype.send;
  WebSocket.prototype.send=function(value){
    try{if(typeof value==='string'&&JSON.parse(value).type==='connect')state.requests++;}catch{}
    return wsSend.call(this,value);
  };
  RTCDataChannel.prototype.send=function(value){
    if(this.label==='control'&&typeof value==='string'){
      try{const m=JSON.parse(value);if(m.type==='quality')quality=m;}catch{}
      if(control!==this){control=this;control.addEventListener('message',ev=>{
        try{const m=JSON.parse(ev.data);if(m.type==='result'&&m.id===id&&m.ok===true)state.ack=performance.now();}catch{}
      });}
    }
    return send.call(this,value);
  };
  document.addEventListener('click',e=>{
    if(state.clicked!==null || !e.target.closest('button[data-device-id]'))return;
    state.clicked=performance.now();
    const video=v();if(!video?.requestVideoFrameCallback)return;
    const next=(t,meta)=>{
      if(video.srcObject && meta.presentedFrames>0 && meta.width>0 && meta.height>0)state.frame=performance.now();
      else video.requestVideoFrameCallback(next);
    };
    video.requestVideoFrameCallback(next);
  },true);
  window.__standbyProbe=()=>{
    if(!state.probe&&state.frame!==null&&quality&&control?.readyState==='open'){
      state.probe=true;send.call(control,JSON.stringify({...quality,id}));
    }
    return {clicked:state.clicked,frame:state.frame,ack:state.ack,requests:state.requests};
  };
})()"""


def standby_endpoint(value):
    """待机测试允许独立根入口和部署的 /new_rc/ 入口，保留既有来源验证。"""
    parsed = urlsplit(value)
    if parsed.path.rstrip("/") == "/new_rc" and not parsed.query and not parsed.fragment:
        return origin(f"{parsed.scheme}://{parsed.netloc}") + "/new_rc"
    return origin(value)


def request_sleeping_device(button, remaining_ms):
    """遇到离线手机时通过真实网页登记；等待设备恢复后由调用方显式点击连接。"""
    button.wait_for(state="visible", timeout=remaining_ms)
    if button.is_enabled():
        return False
    action = button.locator("..").get_by_role("button", name=re.compile(r"^(?:登记唤醒|尝试登记|请求唤醒)"))
    if action.count():
        action.click(timeout=remaining_ms)
    return True


def wake(ctx, endpoint, device_id, timeout):
    start = time.monotonic()
    end = start + timeout
    result = {
        "status": "attempt_incomplete",
        "control_ack": False,
        "first_frame_ms": None,
        "click_to_control_ack_ms": None,
        "connect_messages": 0,
        "actual_path": "unknown",
        "decoded_frames": None,
    }
    page = ctx.new_page()
    try:
        page.add_init_script(OBSERVE_RTC)
        page.add_init_script(WAKE_HOOK)
        page.goto(
            endpoint + "/", wait_until="domcontentloaded", timeout=min(timeout * 1000, 10000)
        )
        if not page.url.startswith(endpoint + "/") or not page.evaluate(
            "window.isSecureContext"
        ):
            raise Stop("unexpected_or_untrusted_origin")
        target = page.locator('button[data-device-id="' + device_id + '"]')
        result["wake_registration_needed"] = request_sleeping_device(target, max(1, int((end-time.monotonic())*1000)))
        target.click(timeout=max(1, int((end - time.monotonic()) * 1000)))
        while time.monotonic() < end:
            state = page.evaluate("()=>window.__standbyProbe()")
            result["connect_messages"] = state["requests"]
            if state["clicked"] is not None and state["frame"] is not None:
                result["first_frame_ms"] = round(state["frame"] - state["clicked"], 1)
                if state["ack"] is not None:
                    result["control_ack"] = True
                    result["click_to_control_ack_ms"] = round(
                        state["ack"] - state["clicked"], 1
                    )
                    break
            page.wait_for_timeout(150)
        rtc = page.evaluate("()=>window.__markerRtc()")
        result["actual_path"] = rtc.get("path", "unknown")
        result["local_type"] = rtc.get("local_type")
        result["remote_type"] = rtc.get("remote_type")
        result["relay_protocol"] = rtc.get("relay_protocol")
        result["decoded_frames"] = rtc.get("decoded_frames")
        result["status"] = classify_wake(result)
    except Exception:
        result["status"] = "page_or_target_unavailable"
    finally:
        result["attempt_wall_s"] = round(time.monotonic() - start, 2)
        try:
            leave = page.locator("#disconnect")
            if leave.is_enabled(timeout=600):
                leave.click(timeout=1000)
        except Exception:
            pass
        page.close()
    return result


def classify_wake(result):
    if result["connect_messages"] < 1:
        return "no_connect_message"
    if result["first_frame_ms"] is None or not result["decoded_frames"]:
        return "first_frame_unconfirmed"
    if not result["control_ack"]:
        return "first_frame_only"
    if result["actual_path"] not in ("direct", "relay"):
        return "path_unconfirmed"
    return "frame_and_control_ack"


def observe(args, emit):
    from playwright.sync_api import sync_playwright

    for k in ("DEBUG", "PWDEBUG", "SSLKEYLOGFILE"):
        os.environ.pop(k, None)
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel="chrome")
        try:
            saved = (
                filter_storage(args.storage_state, args.origin)
                if args.storage_state
                else None
            )
            ctx = chrome.new_context(
                storage_state=saved, accept_downloads=False, ignore_https_errors=False
            )
            ctx.route(
                "**/*",
                lambda r: r.continue_()
                if r.request.url.startswith(args.origin + "/")
                else r.abort(),
            )
            target = args.device_id
            if not saved:
                status, reply = api(
                    ctx, args.origin, "/api/pair", {"code": read_pairing_code()}
                )
                if status != 200:
                    raise Stop("pairing_failed")
                paired = reply.get("deviceId")
                if target and paired and target != paired:
                    raise Stop("paired_target_mismatch")
                target = paired or target
            devices = list_devices(ctx, args.origin)
            if not target and len(devices) == 1:
                target = devices[0].get("id")
            if not isinstance(target, str) or not re.fullmatch(
                r"[A-Za-z0-9_-]{1,128}", target
            ):
                raise Stop("require_one_authorized_device_or_explicit_id")
            if server_presence(ctx, args.origin, target) == "unknown":
                raise Stop("baseline_target_unavailable")
            if not args.screen_off_confirmed:
                if not sys.stdin.isatty():
                    raise Stop("screen_off_confirmation_required")
                if (
                    input(
                        "请确认已结束现存会话、已手动息屏并开始无人操作，输入 START："
                    ).strip()
                    != "START"
                ):
                    raise Stop("screen_off_not_confirmed")
            emit(
                "standby_start",
                requested_minutes=args.minutes,
                sample_interval_s=args.interval,
                power=args.power,
                usb=args.usb,
                screen_off="operator_attested",
                natural_deep_doze="not_verified",
            )
            result = sample_interval(
                lambda: server_presence(ctx, args.origin, target),
                args.minutes * 60,
                args.interval,
                emit,
            )
            emit("standby_end", **result)
            final = wake(ctx, args.origin, target, args.deadline)
            emit("wake", **final)
            emit(
                "complete",
                public_network_acceptance="unverified",
                duration_at_least_30_minutes=result["observed_s"] >= 1800,
                sampled_presence=result["sampled_presence"],
                wake=final["status"],
                natural_deep_doze="not_verified",
                battery="not_measured",
            )
            return (
                0
                if result["coverage_complete"] and not result["sample_counts"]["unknown"]
                and final["status"] == "frame_and_control_ack"
                else 1
            )
        finally:
            chrome.close()


def battery(baseline, enabled, matched):
    for a, b, h in (baseline, enabled):
        if not all(map(math.isfinite, (a, b, h))) or not (0 <= b <= a <= 100 and h > 0):
            raise ValueError("需要未充电的起止电量和正的实际小时数")
    base, active = baseline[0] - baseline[1], enabled[0] - enabled[1]
    comparable = matched and all(
        8 <= hours <= 8.25 for hours in (baseline[2], enabled[2])
    )
    return {
        "baseline_drop_points": base,
        "enabled_drop_points": active,
        "baseline_hours": baseline[2],
        "enabled_hours": enabled[2],
        "matched_conditions_attested": matched,
        "comparable_8h": comparable,
        "extra_drop_points": round(active - base, 2) if comparable else None,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    obs = sub.add_parser("observe")
    obs.add_argument("--origin", type=standby_endpoint, required=True)
    obs.add_argument(
        "--storage-state",
        type=Path,
        help="dedicated Playwright storage_state JSON; omit for hidden pairing-code prompt",
    )
    obs.add_argument(
        "--device-id",
        help="required only if the existing grant contains multiple devices",
    )
    obs.add_argument("--minutes", type=float, default=30)
    obs.add_argument(
        "--interval",
        type=float,
        default=60,
        help="seconds between coordinator-only samples",
    )
    obs.add_argument(
        "--deadline", type=int, default=900, help="seconds for registration, device check and session startup"
    )
    obs.add_argument(
        "--power",
        required=True,
        choices=["unplugged", "usb-powered", "charging", "unknown"],
    )
    obs.add_argument(
        "--usb", required=True, choices=["detached", "data", "power-only", "unknown"]
    )
    obs.add_argument(
        "--screen-off-confirmed",
        action="store_true",
        help="operator has already ended other sessions and turned screen off",
    )
    obs.add_argument(
        "--output", type=Path, required=True, help="new anonymized JSONL file"
    )
    bat = sub.add_parser("battery")
    for name in ("baseline", "enabled"):
        bat.add_argument(
            "--" + name,
            nargs=3,
            type=float,
            required=True,
            metavar=("START_PERCENT", "END_PERCENT", "ACTUAL_HOURS"),
        )
    bat.add_argument("--matched-conditions", action="store_true")
    args = parser.parse_args()
    if args.command == "battery":
        try:
            print(
                json.dumps(
                    battery(args.baseline, args.enabled, args.matched_conditions),
                    indent=2,
                )
            )
        except ValueError as e:
            parser.error(str(e))
        return 0
    if not (
        0 < args.minutes <= 10080
        and 1 <= args.interval <= 3600
        and 1 <= args.deadline <= 1800
    ):
        parser.error("minutes/interval/deadline out of range")
    if args.interval > args.minutes * 60 / 2:
        parser.error(
            "choose an interval short enough to sample the beginning, middle and end"
        )
    try:
        with args.output.open("x", encoding="utf-8", buffering=1) as out:

            def emit(event, **fields):
                row = {"utc": utc(), "event": event, **fields}
                out.write(json.dumps(row, ensure_ascii=False) + "\n")
                out.flush()
                if event not in ("presence",):
                    print(json.dumps(row, ensure_ascii=False), flush=True)

            try:
                return observe(args, emit)
            except (Stop, KeyboardInterrupt) as e:
                emit(
                    "incomplete",
                    reason=str(e) if isinstance(e, Stop) else "interrupted",
                )
                return 2
            except Exception:
                emit("incomplete", reason="observer_failed")
                return 2
    except OSError:
        print("输出必须是现有目录内的新文件。", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
