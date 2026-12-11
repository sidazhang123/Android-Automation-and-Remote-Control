"""The paired Chrome peer only records packets; this fixture cannot power off a device."""

import asyncio


async def verify_shutdown(page, device, live, wait, touch):
    button = page.locator("#shutdown")
    dialog = page.locator("#shutdown-dialog")
    confirm = page.locator("#shutdown-confirm")
    cancel = page.locator("#shutdown-cancel")
    await page.evaluate("""() => {
      window.shutdownTrace = {confirmations: [], sent: []};
      document.addEventListener("click", e => {
        if (e.target.closest("#shutdown-confirm"))
          shutdownTrace.confirmations.push(performance.now());
      }, true);
      const send = RTCDataChannel.prototype.send;
      RTCDataChannel.prototype.send = function (data) {
        if (this.label === "control" && typeof data === "string") {
          const m = JSON.parse(data);
          if (m.type === "shutdown") shutdownTrace.sent.push({time: performance.now(), id: m.id});
        }
        return send.call(this, data);
      };
    }""")

    async def expect_no_command():
        assert not await page.evaluate("shutdownTrace.sent")
        assert not await device.evaluate("fixtureState().shutdowns || []")

    async def advertise():
        await device.evaluate("advertiseShutdown()")
        await wait(page, "!document.querySelector('#shutdown').disabled")

    async def open_mobile():
        if not await page.locator("#mobile-tools").is_visible():
            await page.locator("#open-tools").tap()
        assert await page.locator("#mobile-tools #shutdown").is_visible()
        await button.tap()
        await dialog.wait_for()

    # A paired legacy phone with an open control channel does not advertise support.
    assert not (await button.is_visible() and await button.is_enabled())
    await advertise()
    assert await button.is_visible()
    await button.click()
    await dialog.wait_for()
    assert "合成画面测试机" in await page.locator("#shutdown-title").inner_text()
    await asyncio.sleep(5.2)
    await expect_no_command()
    await cancel.click()
    await dialog.wait_for(state="hidden")

    await touch.send("Emulation.setTouchEmulationEnabled", {"enabled": True, "maxTouchPoints": 5})
    await page.set_viewport_size({"width": 390, "height": 844})
    await open_mobile()
    await confirm.tap()
    assert "5" in await page.locator("#shutdown-message").inner_text()
    await wait(page, "document.querySelector('#shutdown-message').textContent.includes('4')")
    await cancel.tap()
    await dialog.wait_for(state="hidden")
    await asyncio.sleep(4.3)
    await expect_no_command()

    # Replace the active session during its countdown. A newly opened data
    # channel to the same paired device must never inherit the old request.
    await open_mobile()
    await confirm.tap()
    await device.evaluate("endFixtureSession()")
    await dialog.wait_for(state="hidden")
    await page.locator("button[data-device-id]:enabled").click()
    await wait(page, live, 25)
    await advertise()
    await asyncio.sleep(5.2)
    await expect_no_command()

    await open_mobile()
    await confirm.tap()
    confirmed_at = await page.evaluate("shutdownTrace.confirmations.at(-1)")
    # Another activation, even from a queued click handler, must be harmless.
    await confirm.evaluate("b => b.click()")
    await wait(page, "document.querySelector('#shutdown-message').textContent.includes('1')", 6)
    await wait(device, "fixtureState().shutdowns?.length === 1", 10)
    await asyncio.sleep(1.1)
    trace = await page.evaluate("shutdownTrace")
    received = await device.evaluate("fixtureState().shutdowns")
    assert len(trace["sent"]) == len(received) == 1, (trace, received)
    command = trace["sent"][0]
    assert isinstance(command["id"], str) and command["id"] and command["id"] == received[0]["id"]
    assert await button.is_disabled()
    # Both timestamps use the controller's own monotonic clock.
    delay = command["time"] - confirmed_at
    assert delay >= 5000, delay
    return {"shutdown_packets": 1, "confirmed_to_send_ms": round(delay, 1),
            "legacy_capability_gate": True, "desktop_confirmation": True,
            "mobile_cancel": True, "session_replacement_cancel": True}
