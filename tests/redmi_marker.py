"""Measure numbered screen echoes on TestActivity. Public-network topology is verified separately."""

import argparse
import getpass
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.parse import urlsplit
import warnings
import xml.etree.ElementTree as ET

PACKAGE = "dev.lowlatency.remote"
ACTIVITY = r"dev[.]lowlatency[.]remote/(dev[.]lowlatency[.]remote)?[.]TestActivity([[:space:]}]|$)"


class Stop(Exception):
    """Carries only a fixed, nonidentifying reason code."""


def origin(value):
    try:
        u = urlsplit(value)
        if (
            not u.hostname
            or u.username is not None
            or u.password is not None
            or u.path not in ("", "/")
            or u.fragment
            or u.query
            or u.port == 0
            or re.search(r"[\s\\]", value)
        ):
            raise ValueError()
        try:
            loopback = ipaddress.ip_address(u.hostname).is_loopback
        except ValueError:
            loopback = u.hostname == "localhost"
        if u.scheme != "https" and not (u.scheme == "http" and loopback):
            raise ValueError()
        host = u.hostname.encode("idna").decode("ascii").lower()
        if ":" in host:
            host = "[" + host + "]"
        port = (
            ""
            if u.port is None or u.port == (443 if u.scheme == "https" else 80)
            else ":" + str(u.port)
        )
        return f"{u.scheme}://{host}{port}"
    except ValueError:
        raise argparse.ArgumentTypeError(
            "Use a trusted HTTPS origin or an HTTP loopback origin without a path or credentials"
        )


def read_pairing_code():
    if not sys.stdin.isatty():
        raise Stop("interactive_hidden_input_required")
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        try:
            code = getpass.getpass("一次性配对码（隐藏输入）: ").strip()
        except (EOFError, getpass.GetPassWarning):
            raise Stop("interactive_hidden_input_required") from None
    if not code or len(code) > 64:
        raise Stop("invalid_pairing_code")
    return code


def percentile(values, fraction):
    return (
        round(sorted(values)[math.ceil(len(values) * fraction) - 1], 1)
        if values
        else None
    )


class ReadOnlyPhone:
    def __init__(self, serial):
        self.args = ["adb", "-s", serial] if serial else ["adb", "-d"]

    def shell(self, cmd):
        result = subprocess.run(
            [*self.args, "shell", cmd], capture_output=True, timeout=15
        )
        if result.returncode:
            raise Stop("adb_unavailable")
        return result.stdout.decode("utf-8", "replace").strip()

    def require_test_activity(self):
        # Shell returns status tokens only. No other window titles or package data leave the phone.
        check = (
            "f=$(dumpsys window | grep -m1 'mCurrentFocus='); "
            "case \"$f\" in *'=null'*|'') echo empty;; *) "
            f"printf '%s' \"$f\" | grep -Eq '{ACTIVITY}' && echo test || echo other;; esac; "
            "a=$(dumpsys activity activities | grep -m1 -E 'topResumedActivity=|mResumedActivity:'); "
            f"printf '%s' \"$a\" | grep -Eq '{ACTIVITY}' && echo test || echo other"
        )
        for _ in range(6):
            if self.shell(check).split() == ["test", "test"]:
                return
            time.sleep(0.12)
        raise Stop("dedicated_test_activity_not_confirmed")

    def marker_layout(self):
        self.require_test_activity()
        # Only the sample counter, its button and the marker element are needed.
        cmd = (
            "uiautomator dump /proc/self/fd/1 2>/dev/null | tr '>' '\\n' | "
            f"grep -F 'package=\"{PACKAGE}\"' | "
            """grep -E 'content-desc="rc-test-marker"|text="点击计数"|text="[0-9]+"' || true"""
        )
        raw = self.shell(cmd)
        self.require_test_activity()
        nodes = []
        for line in raw.splitlines():
            pos = line.find("<node ")
            if pos < 0:
                continue
            try:
                node = ET.fromstring(line[pos:].rstrip("/ ") + "/>")
            except ET.ParseError:
                continue
            if node.get("package") == PACKAGE:
                nodes.append(node)
        marks = [n for n in nodes if n.get("content-desc") == "rc-test-marker"]
        buttons = [
            n
            for n in nodes
            if n.get("class") == "android.widget.Button" and n.get("text") == "点击计数"
        ]
        counters = [
            n
            for n in nodes
            if n.get("class") == "android.widget.TextView"
            and n.get("text", "").isdigit()
        ]
        if not all(len(group) == 1 for group in (marks, buttons, counters)):
            raise Stop("ambiguous_or_missing_test_controls")

        def rectangle(n):
            nums = list(map(int, re.findall(r"-?\d+", n.get("bounds", ""))))
            if (
                len(nums) != 4
                or min(nums) < 0
                or nums[2] <= nums[0]
                or nums[3] <= nums[1]
            ):
                raise Stop("invalid_test_control_bounds")
            return nums

        sizes = re.findall(r"(\d+)x(\d+)", self.shell("wm size"))
        if not sizes:
            raise Stop("display_size_unavailable")
        return (
            rectangle(marks[0]),
            rectangle(buttons[0]),
            int(counters[0].get("text")),
            list(map(int, sizes[-1])),
        )


OBSERVE_RTC = r"""(() => {
  let peer;
  const send=WebSocket.prototype.send;
  WebSocket.prototype.send=function(data){
    if(typeof data==='string'){
      try{if(JSON.parse(data).type==='connect')window.__markerConnect=performance.now();}catch{}
    }
    return send.call(this,data);
  };
  window.RTCPeerConnection=new Proxy(window.RTCPeerConnection,{
    construct(target,args,newTarget){peer=Reflect.construct(target,args,newTarget);return peer;}
  });
  const kinds=new Set(['host','srflx','prflx','relay']);
  window.__markerRtc=async()=>{
    if(!peer)return {};
    const records=await peer.getStats(),entries=[...records.values()];
    const stream=entries.find(s=>s.type==='inbound-rtp' && (s.kind||s.mediaType)==='video');
    const transport=records.get(stream?.transportId)||entries.find(s=>s.type==='transport'&&s.selectedCandidatePairId);
    const pair=records.get(transport?.selectedCandidatePairId);
    const local=records.get(pair?.localCandidateId),remote=records.get(pair?.remoteCandidateId);
    const l=kinds.has(local?.candidateType)?local.candidateType:null;
    const r=kinds.has(remote?.candidateType)?remote.candidateType:null;
    const proto=[local?.relayProtocol,remote?.relayProtocol].find(v=>['udp','tcp','tls'].includes(v))||null;
    const mime=records.get(stream?.codecId)?.mimeType;
    return {path:l==='relay'||r==='relay'?'relay':l&&r?'direct':'unknown',local_type:l,remote_type:r,
      relay_protocol:proto,codec:['video/H264','video/VP8','video/VP9','video/AV1'].includes(mime)?mime:null,
      rtt_ms:Number.isFinite(pair?.currentRoundTripTime)?Math.round(pair.currentRoundTripTime*1000):null,
      decoded_frames:Number.isFinite(stream?.framesDecoded)?stream.framesDecoded:null};
  };
})()"""

INSTALL_MARKER = r"""([marker,button,width,height])=>{
  const video=document.getElementById('video'),canvas=document.createElement('canvas');
  canvas.width=120;canvas.height=1;
  const ctx=canvas.getContext('2d',{willReadFrequently:true});
  const layoutOk=()=>video.videoWidth>0 && video.videoHeight>0 &&
    Math.abs(Math.log((video.videoWidth/video.videoHeight)/(width/height)))<.08;
  const read=()=>{
    if(!layoutOk())return null;
    const y=(marker[1]+marker[3])/2*video.videoHeight/height;
    ctx.drawImage(video,marker[0]*video.videoWidth/width,y-1,
      (marker[2]-marker[0])*video.videoWidth/width,2,0,0,120,1);
    const px=ctx.getImageData(0,0,120,1).data;let value=0;
    for(let i=0;i<12;i++)if(px[(i*10+5)*4]<128)value|=1<<i;
    return value;
  };
  let active,completion;
  video.addEventListener('pointerdown',()=>{if(active && active.start==null)active.start=performance.now();},true);
  window.__markerRead=read;
  window.__markerArm=([expected,timeout])=>{
    if(active||!layoutOk()||typeof video.requestVideoFrameCallback!=='function')return null;
    const rect=video.getBoundingClientRect(),scale=Math.min(rect.width/video.videoWidth,rect.height/video.videoHeight);
    const w=video.videoWidth*scale,h=video.videoHeight*scale;
    const x=rect.left+(rect.width-w)/2+(button[0]+button[2])/2/width*w;
    const y=rect.top+(rect.height-h)/2+(button[1]+button[3])/2/height*h;
    if(document.elementFromPoint(x,y)!==video)return null;
    completion=new Promise(resolve=>{
      let timer,frame;
      const finish=ms=>{clearTimeout(timer);if(frame!=null)video.cancelVideoFrameCallback(frame);active=null;resolve(ms);};
      active={start:null};timer=setTimeout(()=>finish(null),timeout);
      const inspect=()=>{if(!active)return;if(active.start!=null && read()===expected){finish(performance.now()-active.start);return;}
        frame=video.requestVideoFrameCallback(inspect);};
      frame=video.requestVideoFrameCallback(inspect);
    });
    return [x,y];
  };
  window.__markerResult=()=>completion;
}"""


def open_connection_settings(page):
    settings = page.locator("details#connection-settings")
    if not settings.evaluate("el => el.open"):
        settings.locator("summary").click()


def wait_until(page, condition, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if page.evaluate(condition):
            return
        page.wait_for_timeout(100)
    raise Stop("stage_timeout")


def run(args, result):
    from playwright.sync_api import sync_playwright

    phone = ReadOnlyPhone(args.serial)
    code = read_pairing_code()
    phone.require_test_activity()
    # Prevent Playwright debug output or browser TLS key logs from recording this run.
    for key in ("DEBUG", "PWDEBUG", "SSLKEYLOGFILE"):
        os.environ.pop(key, None)
    with sync_playwright() as automation:
        browser = automation.chromium.launch(channel="chrome", headless=not args.headed)
        try:
            context = browser.new_context(
                accept_downloads=False, ignore_https_errors=False
            )
            page = context.new_page()
            page.add_init_script(OBSERVE_RTC)
            # The test uses the owner's supplied origin only. No credentials are placed in URLs.
            context.route(
                "**/*",
                lambda route: route.continue_()
                if route.request.url.startswith(args.origin + "/")
                else route.abort(),
            )
            result["stage"] = "pairing"
            url = args.origin + ("/?test=direct" if args.direct_only else "/")
            page.goto(url, wait_until="domcontentloaded", timeout=15000)
            if not page.evaluate("window.isSecureContext") or not page.url.startswith(
                args.origin + "/"
            ):
                raise Stop("untrusted_browser_context")
            open_connection_settings(page)
            if not args.direct_only:
                page.locator("#relay-only").set_checked(args.relay_only)
            phone.require_test_activity()
            page.locator("#pair-code").fill(code)
            code = None
            wait_until(
                page, "Number.isFinite(window.__markerConnect)", 15
            )
            devices = page.locator("button[data-device-id]")
            if devices.count() != 1:
                raise Stop("expected_one_freshly_paired_test_device")
            result["stage"] = "first_frame"
            try:
                wait_until(
                    page,
                    "document.querySelector('#video')?.videoWidth>0 && document.querySelector('#video')?.readyState>=2",
                    65,
                )
                result["first_frame_ms"] = round(page.evaluate("performance.now() - window.__markerConnect"), 1)
                wait_until(page, "!document.querySelector('#controls').disabled", 10)
                video = page.locator("#video")
                video.scroll_into_view_if_needed()
                vw, vh = video.evaluate("v=>[v.videoWidth,v.videoHeight]")
                marker, button, initial, native_size = phone.marker_layout()
                width, height = min(
                    (native_size, native_size[::-1]),
                    key=lambda x: abs(math.log((x[0] / x[1]) / (vw / vh))),
                )
                if abs(math.log((width / height) / (vw / vh))) >= 0.08 or any(
                    r[2] > width or r[3] > height for r in (marker, button)
                ):
                    raise Stop("display_geometry_mismatch")
                page.evaluate(INSTALL_MARKER, [marker, button, width, height])
                if page.evaluate("()=>window.__markerRead()") != (initial & 4095):
                    raise Stop("initial_native_and_video_marker_disagree")

                def record_path(after):
                    path = page.evaluate(
                        "async()=>((await window.__markerRtc()).path||'unknown')"
                    )
                    if (
                        not result["observed_paths"]
                        or result["observed_paths"][-1]["path"] != path
                    ):
                        result["observed_paths"].append(
                            {"after_confirmed": after, "path": path}
                        )

                record_path(0)
                result["stage"] = "numbered_echoes"
                for i in range(1, args.count + 1):
                    phone.require_test_activity()
                    point = page.evaluate(
                        "data=>window.__markerArm(data)",
                        [(initial + i) & 4095, args.echo_timeout_ms],
                    )
                    if not point:
                        raise Stop("marker_target_no_longer_visible")
                    page.mouse.click(*point)
                    result["attempted"] += 1
                    elapsed = page.evaluate("()=>window.__markerResult()")
                    if elapsed is None:
                        raise Stop("numbered_video_echo_missing")
                    result["echo_ms"].append(round(elapsed, 1))
                    if i % 10 == 0:
                        record_path(i)
                result["stage"] = "native_confirmation"
                end_marker, end_button, final, _ = phone.marker_layout()
                result["native_count_matches"] = (
                    final == initial + args.count
                    and end_marker == marker
                    and end_button == button
                )
                if not result["native_count_matches"]:
                    raise Stop("native_count_or_layout_changed")
            finally:
                try:
                    result["rtc"] = page.evaluate("()=>window.__markerRtc()")
                except Exception:
                    pass
                try:
                    if page.locator("#disconnect").is_enabled():
                        page.locator("#disconnect").click(timeout=1500)
                except Exception:
                    pass
            if result.get("rtc", {}).get("path") not in (
                "direct",
                "relay",
            ) or not result["rtc"].get("decoded_frames"):
                raise Stop("selected_path_or_decoded_frame_stats_unavailable")
            expected_path = "direct" if args.direct_only else "relay" if args.relay_only else None
            if expected_path and result["rtc"]["path"] != expected_path:
                raise Stop("selected_path_does_not_match_requested_mode")
            result["stage"] = "complete"
        finally:
            browser.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--origin",
        type=origin,
        required=True,
        help="Owner-provided trusted signaling/Web UI origin",
    )
    parser.add_argument(
        "--serial", help="Optional explicit USB ADB device, never included in output"
    )
    parser.add_argument(
        "--count", type=int, choices=range(1, 101), metavar="1..100", default=20
    )
    parser.add_argument(
        "--echo-timeout-ms",
        type=int,
        default=3000,
        choices=range(500, 15001),
        metavar="500..15000",
    )
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--direct-only", action="store_true", help="Use the dedicated direct ICE diagnostic page")
    modes.add_argument("--relay-only", action="store_true", help="Start with TURN using the Web control page")
    parser.add_argument("--headed", action="store_true")
    parser.add_argument(
        "--output", type=Path, help="Write an anonymized JSON result to a new file"
    )
    args = parser.parse_args()
    if args.output and args.output.exists():
        parser.error("Choose a fresh result path")
    result = {
        "test": "redmi_12bit_marker",
        "outcome_scope": "numbered_screen_echoes",
        "public_network_acceptance": "unverified",
        "stage": "preflight",
        "requested": args.count,
        "attempted": 0,
        "echo_ms": [],
        "observed_paths": [],
        "native_count_matches": False,
        "outcome": "incomplete",
    }
    try:
        run(args, result)
        result["outcome"] = "passed"
    except Stop as e:
        result["reason"] = e.args[0]
    except KeyboardInterrupt:
        result["reason"] = "operator_interrupted"
    except Exception:
        # Browser and ADB exception messages can include origins, device IDs, or entered values.
        result["reason"] = "local_browser_adb_or_environment_error"
    result["confirmed"] = len(result["echo_ms"])
    result["attempts_without_confirmed_echo"] = (
        result["attempted"] - result["confirmed"]
    )
    result["p50_ms"] = percentile(result["echo_ms"], 0.5)
    result["p95_ms"] = percentile(result["echo_ms"], 0.95)
    raw = json.dumps(result, indent=2, ensure_ascii=False)
    if args.output:
        try:
            with args.output.open("x", encoding="utf-8") as out:
                out.write(raw + "\n")
        except OSError:
            print("Result file could not be created.", file=sys.stderr)
            print(raw)
            return 2
    print(raw)
    return 0 if result["outcome"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
