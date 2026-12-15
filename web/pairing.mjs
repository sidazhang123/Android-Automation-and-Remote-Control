// 配对码、设备选择和最近一次待机报告的纯展示逻辑。
export function parsePairCode(raw) {
  const code = raw.normalize("NFKC").trim().replace(/[\s-]/g, "").toUpperCase();
  if (/^[0-9]{8}$/.test(code)) return { code, format: "short" };
  if (/^[A-Z2-7]{13}$/.test(code)) return { code, format: "legacy" };
  return null;
}

export function pairedTarget(response, devices, previousIds) {
  if (typeof response?.deviceId === "string" && response.deviceId) {
    return devices?.find((d) => d.id === response.deviceId) ?? null;
  }
  // The old service only returned "ok". Infer a target solely from an unambiguous change.
  if (!devices?.length) return null;
  if (devices.length === 1) return devices[0];
  const added = devices.filter((d) => !previousIds.has(d.id));
  return added.length === 1 ? added[0] : null;
}

// 由协调服务判断待机凭据是否仍有效。旧服务只提供 online，无法判断设备是否在待机。
export function deviceAvailability(device) {
  if (device.availability === undefined) return device.online === true ? "connectable" : "offline";
  if (device.availability === "connectable" || device.availability === "wakeable") return device.availability;
  return "offline";
}

// 由服务端控制样本有效期。始终注明电量的报告时间，不能把唤醒前的读数当作实时电量。
export function deviceReport(device, formatTime) {
  const state = deviceAvailability(device);
  if (state === "offline") return "近期未收到待机信号，无法确认手机是否关机。";
  const {standbySeenAt, batteryPercent, batteryAt} = device;
  const validTime = (at) => Number.isSafeInteger(at) && at > 0 && at <= 8640000000000;
  const hasBattery = Number.isInteger(batteryPercent) && batteryPercent >= 0 &&
    batteryPercent <= 100 && validTime(batteryAt);
  if (state === "wakeable" && validTime(standbySeenAt)) {
    const battery = hasBattery && batteryAt === standbySeenAt ? " · 电量 " + batteryPercent + "%" : "";
    return "最近待机报告 " + formatTime(new Date(standbySeenAt * 1000)) + battery + "。";
  }
  if (state === "wakeable") return "近期收到手机的待机信号。";
  return "手机已连上协调服务。" + (hasBattery ?
    "最近报告 " + formatTime(new Date(batteryAt * 1000)) + " · 电量 " + batteryPercent + "%。" : "");
}
