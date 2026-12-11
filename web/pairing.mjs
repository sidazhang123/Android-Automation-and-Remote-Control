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
