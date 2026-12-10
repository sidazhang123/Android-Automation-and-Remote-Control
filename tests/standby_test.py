"""Local evidence checks. Optional --server EXE runs a four-second synthetic Chrome scenario."""

import argparse
import asyncio
import contextlib
import json
import os
import secrets
import socket
import sys
import tempfile
import unittest
from pathlib import Path

from standby import battery, classify_wake, presence_summary, sample_interval

HERE = Path(__file__).resolve().parent


class EvidenceTests(unittest.TestCase):
    def test_scheduled_cache_sampling(self):
        clock = [0.0]
        reports = []
        summary = sample_interval(
            lambda: "online",
            1800,
            60,
            lambda event, **fields: reports.append((event, fields)),
            lambda: clock[0],
            lambda n: clock.__setitem__(0, clock[0] + n),
        )
        self.assertEqual(len(reports), 31)
        self.assertEqual(summary["sampled_presence"], "online_at_all_samples")

    def test_unknown_offline_and_gap(self):
        for samples, expected in [
            ([], "inconclusive"),
            ([(0, "online"), (1800, "online")], "inconclusive"),
            ([(0, "unknown"), (60, "online")], "inconclusive"),
            ([(0, "offline"), (60, "online")], "offline_observed"),
        ]:
            self.assertEqual(
                presence_summary(samples, 60, 60, 10)["sampled_presence"], expected
            )
        self.assertFalse(
            presence_summary([(0, "online"), (5, "online")], 5, 1800, 60)[
                "coverage_complete"
            ]
        )

    def test_first_frame_and_ack_separate(self):
        result = dict(
            connect_messages=1,
            decoded_frames=12,
            first_frame_ms=280,
            control_ack=False,
            actual_path="direct",
        )
        self.assertEqual(classify_wake(result), "first_frame_only")
        result["control_ack"] = True
        self.assertEqual(classify_wake(result), "frame_and_control_ack")
        result["decoded_frames"] = 0
        self.assertEqual(classify_wake(result), "first_frame_unconfirmed")

    def test_battery_comparison(self):
        self.assertIsNone(
            battery((80, 79, 0.5), (80, 78, 0.5), True)["extra_drop_points"]
        )
        self.assertIsNone(battery((80, 77, 8), (80, 75, 8), False)["extra_drop_points"])
        self.assertIsNone(
            battery((80, 77, 24), (80, 75, 24), True)["extra_drop_points"]
        )
        self.assertEqual(
            battery((80, 77, 8), (80, 75, 8), True)["extra_drop_points"], 2
        )
        with self.assertRaises(ValueError):
            battery((80, 81, 8), (80, 75, 8), True)


async def real_fixture(server):
    import websockets
    from playwright.async_api import async_playwright

    with tempfile.TemporaryDirectory(prefix="rc-standby-fixture-") as folder:
        work = Path(folder)
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        root = f"http://127.0.0.1:{port}"
        env = {k: v for k, v in os.environ.items() if not k.startswith("RC_")}
        env.update(
            RC_ORIGIN=root,
            RC_LISTEN=f"127.0.0.1:{port}",
            RC_DATABASE=str(work / "synthetic.sqlite"),
            RC_WEB=str(HERE.parent / "web"),
        )
        proc = await asyncio.create_subprocess_exec(
            str(server),
            env=env,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
        )
        observer = None
        try:
            async with async_playwright() as pw:
                br = await pw.chromium.launch(channel="chrome")
                try:
                    phone = await br.new_context()
                    owner = await br.new_context()
                    dev = await (
                        await phone.request.post(
                            root + "/api/device/enroll",
                            data={
                                "name": "standby fixture",
                                "installationKey": secrets.token_urlsafe(32),
                            },
                        )
                    ).json()
                    headers = {"Authorization": "Bearer " + dev["deviceToken"]}
                    pin = await (
                        await phone.request.post(
                            root + "/api/device/pairing", headers=headers, data={}
                        )
                    ).json()
                    paired = await owner.request.post(
                        root + "/api/pair",
                        headers={"Origin": root},
                        data={"code": pin["code"]},
                    )
                    assert paired.ok
                    state = work / "test-private.json"
                    await owner.storage_state(path=str(state))
                    page = await phone.new_page()
                    await page.route(
                        "**/__fixture",
                        lambda r: r.fulfill(
                            content_type="text/html", body="<title>fixture</title>"
                        ),
                    )
                    await page.goto(root + "/__fixture")
                    # The production handset acknowledges quality; add that behavior to the existing media fixture.
                    await page.evaluate("""()=>{const Base=window.RTCPeerConnection;
                      window.RTCPeerConnection=new Proxy(Base,{construct(t,args,newTarget){
                        const pc=Reflect.construct(t,args,newTarget);pc.addEventListener('datachannel',e=>{
                          const ch=e.channel;if(ch.label==='control')ch.addEventListener('message',e=>{
                            const m=JSON.parse(e.data);if(m.type==='quality'&&m.id)
                              ch.send(JSON.stringify({type:'result',id:m.id,ok:true}));});});return pc;}});}""")
                    async with websockets.connect(
                        root.replace("http:", "ws:") + "/ws", extra_headers=headers
                    ) as ws:

                        async def sender(m):
                            await ws.send(json.dumps(m))

                        await page.expose_function("toCoordinator", sender)
                        await page.evaluate(
                            (HERE / "web_fixture.js").read_text(encoding="utf8")
                        )
                        flags = []
                        report = work / "report.jsonl"

                        async def forward():
                            async for line in ws:
                                m = json.loads(line)
                                if m["type"] == "session":
                                    rows = [
                                        json.loads(s)
                                        for s in report.read_text(
                                            encoding="utf8"
                                        ).splitlines()
                                    ]
                                    flags.append(
                                        any(x["event"] == "standby_end" for x in rows)
                                    )
                                await page.evaluate("m=>window.fromCoordinator(m)", m)

                        reader = asyncio.create_task(forward())
                        try:
                            observer = await asyncio.create_subprocess_exec(
                                sys.executable,
                                str(HERE / "standby.py"),
                                "observe",
                                "--origin",
                                root,
                                "--storage-state",
                                str(state),
                                "--minutes",
                                "0.066667",
                                "--interval",
                                "1",
                                "--deadline",
                                "20",
                                "--power",
                                "unknown",
                                "--usb",
                                "unknown",
                                "--screen-off-confirmed",
                                "--output",
                                str(report),
                                stdout=asyncio.subprocess.DEVNULL,
                                stderr=asyncio.subprocess.DEVNULL,
                            )
                            await asyncio.wait_for(observer.wait(), 45)
                            rows = [
                                json.loads(s)
                                for s in report.read_text(encoding="utf8").splitlines()
                            ]
                            wake = next((x for x in rows if x["event"] == "wake"), {})
                            assert (
                                observer.returncode == 0
                                and flags == [True]
                                and wake.get("status") == "frame_and_control_ack"
                            ), [
                                (r["event"], r.get("status"), r.get("reason"))
                                for r in rows
                            ]
                            assert rows[-1]["duration_at_least_30_minutes"] is False
                            print(
                                json.dumps(
                                    dict(
                                        fixture="synthetic_4s",
                                        real_phone=False,
                                        started_only_after_standby=flags,
                                        first_frame_ms=wake["first_frame_ms"],
                                        control_ack=wake["control_ack"],
                                        path=wake["actual_path"],
                                    )
                                )
                            )
                        finally:
                            reader.cancel()
                            with contextlib.suppress(asyncio.CancelledError):
                                await reader
                finally:
                    await br.close()
        finally:
            for child in (observer, proc):
                if child and child.returncode is None:
                    child.terminate()
                    await child.wait()


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--server", type=Path)
    args = p.parse_args()
    result = unittest.TextTestRunner(verbosity=2).run(
        unittest.defaultTestLoader.loadTestsFromTestCase(EvidenceTests)
    )
    if not result.wasSuccessful():
        raise SystemExit(1)
    if args.server:
        asyncio.run(real_fixture(args.server.resolve(strict=True)))
