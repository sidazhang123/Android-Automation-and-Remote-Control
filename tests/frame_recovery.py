"""Browser integration checks on synthetic color markers, invoked by web_e2e.py."""
import asyncio
import time


async def verify_recovery(owner, source, relay, turn):
    await owner.evaluate("""() => {
      const v=document.querySelector('#video'), canvas=document.createElement('canvas');
      canvas.width=320;canvas.height=40;
      const ctx=canvas.getContext('2d',{willReadFrequently:true});
      window.readMarker=()=>{
        ctx.drawImage(v,0,0);
        let n=0;
        for(let i=0;i<10;i++) if(ctx.getImageData(22+28*i,22,1,1).data[0]>160) n|=1<<i;
        return n;
      };
    }""")

    async def seen(expected, timeout=10):
        start = time.monotonic()
        while time.monotonic() - start < timeout:
            if await owner.evaluate("window.readMarker()") == expected:
                return round((time.monotonic()-start)*1000)
            await asyncio.sleep(0.08)
        actual = await owner.evaluate("window.readMarker()")
        state = await source.evaluate("window.fixtureState()")
        rtc = await source.evaluate("window.fixtureStats()")
        status = await owner.locator("#session-state").text_content()
        raise AssertionError(f"marker {expected} missing: got {actual}, status={status}, sender={rtc}, state={state}")

    assert await source.evaluate("window.fixtureState().refreshes") >= 1
    assert await owner.evaluate("window.readMarker()") == 0
    # Let the source settle, then ensure a genuinely static image does not cause
    # the browser to request keyframes continuously.
    await asyncio.sleep(2)
    initial = await source.evaluate("window.fixtureState().refreshes")
    await asyncio.sleep(5)
    idle = await source.evaluate("window.fixtureState().refreshes")
    assert idle == initial, (initial, idle)
    assert await source.evaluate("window.fixtureState().generatedKeys") > 0

    await source.evaluate("window.stallCapture()")
    newest = await source.evaluate("window.advanceMarker()")
    stall_ms = await seen(newest, 18)
    assert await source.evaluate("window.fixtureState().refreshes") > idle

    before = await owner.evaluate("window.readMarker()")
    if not turn:
        final = await source.evaluate("window.advanceMarker()")
        rtc = await source.evaluate("window.fixtureStats()")
        assert rtc["local"] != "relay" and rtc["remote"] != "relay", rtc
        return {
            "static_first_without_input": True,
            "idle_refresh_requests": idle - initial,
            "stalled_source_recovered_ms": stall_ms,
            "subsequent_marker_ms": await seen(final),
            "rtc": rtc,
        }

    async def gate(command):
        turn.stdin.write(command + b"\n")
        await turn.stdin.drain()
        return (await asyncio.wait_for(turn.stdout.readline(), 3)).strip()

    health_before = await source.evaluate("window.fixtureState().healthPolls")
    assert await gate(b"block-rtp") == b"blocked"
    try:
        for _ in range(12):
            newest = await source.evaluate("window.advanceMarker()")
            await asyncio.sleep(0.13)
        blocked = await owner.evaluate("window.readMarker()")
        assert blocked < newest, "video continued despite media loss gate"
        await source.wait_for_function(
            "n => window.fixtureState().healthPolls > n", arg=health_before, timeout=4000
        )
    finally:
        dropped = int(await gate(b"allow-rtp"))
    assert dropped > 0, "No media RTP traversed the gate"
    # The final marker is static. No action or change on the sender may be used
    # to wake this stream after network restoration.
    recovery_ms = await seen(newest, 20)
    final = await source.evaluate("window.advanceMarker()")
    subsequent_ms = await seen(final)
    rtc = await source.evaluate("window.fixtureStats()")
    assert (rtc["local"] == "relay" or rtc["remote"] == "relay") == relay, rtc
    return {
        "static_first_without_input": True,
        "idle_refresh_requests": idle - initial,
        "stalled_source_recovered_ms": stall_ms,
        "marker_before_loss": before,
        "marker_during_loss": blocked,
        "target_after_loss": newest,
        "rtp_packets_dropped": dropped,
        "control_responding_during_loss": True,
        "recovered_after_network_restore_ms": recovery_ms,
        "subsequent_marker_ms": subsequent_ms,
        "rtc": rtc,
    }
