"""Send text through the public Web form to the dedicated, focused Android test editor."""

import argparse
import ipaddress
import json
import os
from pathlib import Path
import re
import socket
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET

from redmi_marker import PACKAGE, ReadOnlyPhone, Stop, open_connection_settings, origin, wait_until


SAMPLES = (
    ("ascii", "Code 42!"),
    ("chinese", "远控中文"),
    ("mixed", "图A，9！"),
    ("repeat", "图A，9！"),
)


def prepare(page):
    """Call before navigating a fresh, disposable, paired browser to the Web UI."""
    page.add_init_script("""(() => {
        let pc;
        const Native = window.RTCPeerConnection;
        window.RTCPeerConnection = class extends Native {
            constructor(config) {
                super(config);
                pc = this;
            }
        };
        window.__textUsesPublicRelay = async () => {
            if (!pc || pc.getConfiguration().iceTransportPolicy !== 'relay') return false;
            const stats = await pc.getStats();
            const video = [...stats.values()].find(s => s.type === 'inbound-rtp' && s.kind === 'video');
            const transport = stats.get(video?.transportId);
            const pair = stats.get(transport?.selectedCandidatePairId);
            const local = stats.get(pair?.localCandidateId);
            if (!video?.framesDecoded || pair?.state !== 'succeeded' || local?.candidateType !== 'relay')
                return false;
            const expected = 'turns:' + location.hostname + ':' + (location.port || '443') + '?transport=tcp';
            const urls = pc.getConfiguration().iceServers.flatMap(s => [].concat(s.urls))
                .filter(url => /^turns?:/i.test(url));
            return urls.length > 0 && urls.every(url => url === expected) &&
                (!local.url || local.url === expected) && (!local.relayProtocol || local.relayProtocol === 'tls');
        };
    })();""")


def require_public_origin(url):
    u = urlsplit(url)
    if u.scheme != "https" or not u.hostname:
        raise Stop("public_https_origin_required")
    addresses = socket.getaddrinfo(u.hostname, u.port or 443, type=socket.SOCK_STREAM)
    if not addresses or not all(ipaddress.ip_address(a[4][0]).is_global for a in addresses):
        raise Stop("public_origin_not_confirmed")


def require_editor(phone):
    phone.require_test_activity()
    # Only query the current editor in the active input-method client, not its history.
    # Filter on-device so the host never receives other editor contents or package names.
    status = phone.shell(r"""dumpsys input_method | awk '
        /^Input method client state/ { client=1; edit=0; served=0; active=0; pkg=0; kind=0 }
        client && /^  mActive=true/ { active=1 }
        client && /^  mServedView=android\.widget\.EditText/ { served=1 }
        client && /^  mCurrentTextBoxAttribute:/ { edit=1; next }
        edit && /^    inputType=/ && $1 !~ /^inputType=(0x)?0$/ { kind=1 }
        edit && /^    packageName=dev\.lowlatency\.remote([[:space:]]|$)/ { pkg=1 }
        edit && /^  [^ ]/ {
            if (active && served && pkg && kind) ok=1;
            edit=0; client=0
        }
        END {print ok ? "yes" : "no"}'""")
    if status != "yes":
        raise Stop("focus_the_empty_Chinese_test_editor")


def keyboard_state(phone):
    # Keep the concrete settings on the phone. Compare opaque digests in memory.
    if phone.shell("ime=$(settings get secure default_input_method); "
                   "case \"$ime\" in ''|null|dev.lowlatency.remote/*) echo no;; *) echo yes;; esac") != "yes":
        raise Stop("normal_user_keyboard_not_selected")
    state = []
    for key in ("default_input_method", "enabled_input_methods"):
        digest = phone.shell("settings get secure " + key + " | sha256sum").split()
        if not digest or not re.fullmatch("[0-9a-f]{64}", digest[0]):
            raise Stop("ime_state_unavailable")
        state.append(digest[0])
    return tuple(state)


def exact_native_text(phone, expected):
    phone.require_test_activity()
    # UIAutomator may suspend accessibility/IME services. Run it only after
    # the final acknowledgement, never between a focus check and an injection.
    raw = phone.shell(
        "uiautomator dump /proc/self/fd/1 2>/dev/null | tr '>' '\\n' | "
        f"grep -F 'package=\"{PACKAGE}\"' | "
        """grep -E 'content-desc="rc-test-marker"|class="android.widget.EditText"' || true"""
    )
    phone.require_test_activity()
    nodes = []
    for line in raw.splitlines():
        start = line.find("<node ")
        if start >= 0:
            nodes.append(ET.fromstring(line[start:].rstrip("/ ") + "/>"))
    editors = [n for n in nodes if n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"]
    return (sum(n.get("content-desc") == "rc-test-marker" for n in nodes) == 1 and
            len(editors) == 1 and editors[0].get("text") == expected)


def exercise(page, phone):
    """Use an already connected normal Web page. The user focuses the empty TestActivity editor."""
    require_public_origin(page.url)
    wait_until(page, "!document.querySelector('#controls').disabled", 70)
    if not page.evaluate("()=>window.__textUsesPublicRelay()"):
        raise Stop("public_same_origin_tls_relay_not_selected")
    keyboard_before = keyboard_state(phone)
    sent = []
    for label, value in SAMPLES:
        require_editor(phone)
        if not page.evaluate("()=>window.__textUsesPublicRelay()"):
            raise Stop("public_relay_lost")
        page.locator("#text").fill(value)
        page.locator("#send-text").click()
        try:
            wait_until(page, "document.querySelector('#text').value === ''", 17)
        except Stop:
            raise Stop("web_did_not_ack_" + label) from None
        sent.append(label)
    if not page.evaluate("()=>window.__textUsesPublicRelay()"):
        raise Stop("public_relay_lost")
    if not exact_native_text(phone, "".join(value for _, value in SAMPLES)):
        raise Stop("native_editor_text_mismatch")
    if keyboard_state(phone) != keyboard_before:
        raise Stop("default_or_enabled_ime_changed")
    return {"acknowledged": sent, "native_editor_exact": True, "same_public_tls_relay": True,
            "default_and_enabled_ime_unchanged": True}


def main():
    from playwright.sync_api import sync_playwright

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--origin", required=True, type=origin)
    parser.add_argument("--state", required=True, type=Path, help="Private state of a paired disposable test browser")
    parser.add_argument("--serial", help="Optional USB serial")
    args = parser.parse_args()
    try:
        for key in ("DEBUG", "PWDEBUG", "SSLKEYLOGFILE"):
            os.environ.pop(key, None)
        require_public_origin(args.origin)
        phone = ReadOnlyPhone(args.serial)
        require_editor(phone)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel="chrome", headless=True)
            try:
                context = browser.new_context(storage_state=args.state, accept_downloads=False)
                page = context.new_page()
                prepare(page)
                page.goto(args.origin, wait_until="networkidle", timeout=20000)
                devices = page.locator("button[data-device-id]")
                if devices.count() != 1 or not devices.first.is_enabled():
                    raise Stop("expected_one_paired_online_test_device")
                open_connection_settings(page)
                page.locator("#relay-only").check()
                devices.first.click()
                try:
                    result = exercise(page, phone)
                finally:
                    if page.locator("#disconnect").is_enabled():
                        page.locator("#disconnect").click(timeout=2000)
            finally:
                browser.close()
        print(json.dumps(result))
        return 0
    except Stop as error:
        print(json.dumps({"passed": False, "reason": error.args[0]}))
    except KeyboardInterrupt:
        print(json.dumps({"passed": False, "reason": "interrupted"}))
    except Exception:
        print(json.dumps({"passed": False, "reason": "environment_or_browser_error"}))
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
