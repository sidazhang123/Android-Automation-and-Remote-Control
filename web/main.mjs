import {
  PeerSession,
  VideoRecovery,
  effectiveQuality,
  profiles,
  fileBudget,
  GestureMotion,
  readMetrics,
  videoPoint,
} from "./rtc.mjs?v=relay-gate-1";
import { setupAutomation } from "./automation.mjs?v=2";
import { FileTransfer, validName } from "./files.mjs";
import { parsePairCode, pairedTarget, deviceAvailability } from "./pairing.mjs?v=availability-1";
import { DirectCheck } from "./direct-check.mjs";
import { setupWakeNotifications } from "./wake-push.mjs?v=notify-button-1";
import { createActivityLog, localTime } from "./activity-log.mjs?v=console-log-2";

const $ = (id) => document.getElementById(id);
const log = createActivityLog($("activity-log"), $("activity-empty"));
const activity = log.write;
const availabilityLabel = {connectable: "可连接", wakeable: "待机 · 可唤醒", offline: "离线"};
let attemptStartedAt = 0;
const put = (id, value) => {
  $(id).textContent = value;
};
const status = (message) => {
  if ($("session-state").textContent !== message) activity(message);
  put("session-state", message);
  put("overlay-status", message);
};
const notice = (message) => put("action-status", message);
const video = $("video");
let peer = null,
  transfer = null,
  ws = null,
  target = null,
  display = null,
  previousVideo = null,
  pathMode = null;
let retry = 0,
  retryTimer,
  sessionTimer,
  metricTimer,
  heartbeat,
  lastPong = 0,
  lastInput = 0,
  seq = 0,
  fetchVersion = 0;
let controlsReady = false,
  composing = false,
  pendingText = null,
  userQuality = null,
  desired = null;
let recovery = null, frameCallback = 0, nextHealthPoll = 0, missedHealth = 0;
let relayDeadline = 0, relayDeadlineTimer, relayGateNegotiated = false;
let recoveryQuality = false, lastVideoReconnect = -Infinity;
let networkGrade = "normal",
  badSamples = 0,
  severeSamples = 0,
  goodSamples = 0,
  scrolling = false;
let videoTarget = 700000,
  videoMeasured = 0,
  advertisedBudget = null;
const motion = new GestureMotion();
let knownDevices = [];
let deviceListStale = false;
const wakeChanges = new Set();
const readyDevices = new Set();
const pointers = new Map(),
  pendingMoves = new Map();
let moveFrame = 0;
const appBase = new URL("./", import.meta.url);
const automation = setupAutomation({request, appBase, log, current: () => target,
  device: id => knownDevices.find(d => d.id === id), stale: () => deviceListStale});
const testMode = appBase.pathname === "/" ? new URLSearchParams(location.search).get("test") : null;
const cloudflareTest = testMode === "cloudflare-ipv6";
const directTest = testMode === "direct" || cloudflareTest;
const relaySwitch = $("relay-only");
let cloudflareOptIn = null;
let directReport = null;
function renderDirectReport(report) {
  if (report && report === directReport) put("direct-output", report.text());
}
if (directTest) {
  $("relay-preference").hidden = true;
  $("direct-report").hidden = false;
  put("connection-note", "公网直连诊断最多等待 40 秒，配对后会自动开始。结束后可复制诊断结果。");
  $("copy-report").onclick = async () => {
    try {
      await navigator.clipboard.writeText($("direct-output").textContent);
      put("copy-feedback", "已复制");
    } catch {
      const range = document.createRange();
      range.selectNodeContents($("direct-output"));
      const selection = window.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
      put("copy-feedback", "已选中摘要，可使用系统复制");
    }
  };
}
function updateCloudflareConsent() {
  if (!cloudflareOptIn) return;
  const active = Boolean(target);
  cloudflareOptIn.disabled = active;
  $("devices").inert = $("pair-form").inert = active || !cloudflareOptIn.checked;
}
if (cloudflareTest) {
  cloudflareOptIn = document.createElement("input");
  cloudflareOptIn.type = "checkbox";
  cloudflareOptIn.id = "cloudflare-opt-in";
  cloudflareOptIn.autocomplete = "off";
  cloudflareOptIn.checked = false;
  cloudflareOptIn.setAttribute("aria-describedby", "cloudflare-note");
  const label = document.createElement("label");
  label.className = "switch";
  label.append(cloudflareOptIn, "允许本次连接使用 Cloudflare STUN");
  const note = document.createElement("p");
  note.id = "cloudflare-note";
  note.className = "note";
  note.textContent = "勾选后选择设备或输入配对码。控制浏览器会向 Cloudflare 查询公网映射，Cloudflare 可见本机出口地址。请在摘要中核对 Cloudflare 是否返回 IPv6 映射，以及实际选中的直连路径。";
  document.querySelector(".device-column").prepend(label, note);
  cloudflareOptIn.onchange = updateCloudflareConsent;
  updateCloudflareConsent();
}
function wrap(fn, show = notice) {
  return (...args) =>
    Promise.resolve()
      .then(() => fn(...args))
      .catch((e) => show(e.message || String(e)));
}
function makeButton(label, action) {
  const b = document.createElement("button");
  b.type = "button";
  b.textContent = label;
  b.onclick = wrap(action);
  return b;
}
async function request(path, body) {
  const r = await fetch(new URL(path, appBase), {
    method: body ? "POST" : "GET",
    credentials: "same-origin",
    cache: "no-store",
    headers: body ? { "Content-Type": "application/json" } : {},
    body: body ? JSON.stringify(body) : undefined,
  }).catch(() => {
    throw Error("无法连接协调服务，请检查网络后重试");
  });
  const j = await r.json().catch(() => ({}));
  if (!r.ok) {
    if (r.status === 401 && j.error === "login_required") {
      location.replace(appBase.href);
      throw Error("入口登录已到期，请重新输入密码");
    }
    const err = Error(
      explain(j.error || j.message || "请求失败（" + r.status + "）"),
    );
    err.status = r.status;
    throw err;
  }
  return j;
}
function explain(value) {
  return (
    {
      unpaired: "请先使用手机配对码授权此浏览器",
      invalid_or_expired_code: "配对码无效或已过期，请在手机上重新生成",
      forbidden: "当前浏览器没有控制该设备的授权",
      revoked: "设备主人已撤销授权",
      authorization_expired: "浏览器授权已失效",
      device_offline: "手机当前无法连接，可刷新列表查看状态",
      automation_disabled: "请先在手机上启用自动化流程",
      module_unknown: "手机模块已更新，请重新选择",
      command_not_pending: "手机已领取此任务或指令已过期",
      command_conflict: "指令编号已使用，请刷新后再试",
      run_not_active: "该流程已经结束",
      queue_full: "待执行的指令较多，请稍后再试",
      device_busy: "设备正被另一个会话控制",
      device_not_ready: "设备尚未准备好画面",
      wake_failed: "手机唤醒失败，请在手机上检查服务状态",
      local_unlock_required: "手机需要在本机解锁后继续",
      wake_timeout: "等待手机唤醒超时，请稍后重试",
      unsupported_push_subscription: "当前浏览器的推送服务暂不受支持。",
      push_subscription_unavailable: "该浏览器的推送订阅暂时无法登记，请重新开启通知。",
      relay_denied: "当前会话不允许中继",
      relay_unavailable: "服务器未配置可用中继",
      relay_busy: "中继并发额度已满",
      rate_limit: "请求过于频繁，请稍后再试",
      peer_ended: "对端已结束会话",
      capture_permission: "手机未取得屏幕采集授权。请在手机高级设置中检查 Root 后再连接。",
      capture_bind: "Root 采集助手连接失败。请在手机高级设置中检查 Root，并查看最近日志。",
      capture_mirror: "Root 助手已连接，但手机未能建立屏幕镜像。请查看手机最近日志。",
      peer_disconnected: "设备连接已中断",
      device_reconnected: "手机已重新上线",
    }[value] || value
  );
}
const connectionSettings = $("connection-settings");
connectionSettings.addEventListener("toggle", () => {
  if (connectionSettings.open && !target) $("pair-code").focus({preventScroll: true});
});
// A connected phone uses the whole viewport. Keep one set of controls/listeners
// and move it into a native modal while the tools are open on a small screen.
const mobileView = matchMedia("(max-width: 760px), (hover: none) and (pointer: coarse)");
const toolSheet = $("mobile-tools");
const toolButton = $("open-tools");
const statsPanel = document.querySelector(".stats");
const fullscreenButton = $("toggle-fullscreen");
let sessionFullscreen = false;
function closeTools(rewindHistory = true) {
  if (!toolSheet.open) return;
  cancelShutdown();
  toolSheet.close();
  $("tools-home").append($("tool-content"));
  $("tool-content").prepend(statsPanel);
  $("workspace-heading").append($("disconnect"));
  $("report-home").append($("direct-report"));
  toolButton.setAttribute("aria-expanded", "false");
  if (rewindHistory && history.state?.remoteToolSheet) history.back();
}
function openTools() {
  if (!target || !mobileView.matches || toolSheet.open) return;
  releasePointers();
  $("tools-target").textContent = $("active-device").textContent;
  $("sheet-body").append($("tool-content"), $("direct-report"));
  $("network-tools").querySelector("summary").after(statsPanel);
  $("sheet-actions").append($("disconnect"));
  fullscreenButton.hidden = !document.fullscreenEnabled;
  fullscreenButton.textContent = document.fullscreenElement ? "退出全屏" : "进入全屏";
  toolButton.setAttribute("aria-expanded", "true");
  if (!history.state?.remoteToolSheet)
    history.pushState({...history.state, remoteToolSheet: true}, "");
  toolSheet.showModal();
  $("close-tools").focus({preventScroll: true});
}
$("close-tools").onclick = () => closeTools();
toolSheet.addEventListener("cancel", (event) => {
  event.preventDefault();
  closeTools();
});
let backdropPressed = false;
function outsideSheet(event) {
  const r = toolSheet.getBoundingClientRect();
  return event.target === toolSheet && (event.clientX < r.left || event.clientX > r.right ||
    event.clientY < r.top || event.clientY > r.bottom);
}
toolSheet.onpointerdown = (event) => { backdropPressed = outsideSheet(event); };
toolSheet.onclick = (event) => {
  if (backdropPressed && outsideSheet(event)) closeTools();
  backdropPressed = false;
};
window.addEventListener("popstate", () => {
  if (!history.state?.remoteToolSheet) closeTools(false);
  else if (mobileView.matches && target) openTools();
});
mobileView.addEventListener("change", () => { if (!mobileView.matches) closeTools(); });
document.addEventListener("fullscreenchange", () => {
  if (!document.fullscreenElement) sessionFullscreen = false;
  fullscreenButton.textContent = document.fullscreenElement ? "退出全屏" : "进入全屏";
});
fullscreenButton.onclick = async () => {
  try {
    if (document.fullscreenElement) await document.exitFullscreen();
    else {
      await document.documentElement.requestFullscreen();
      sessionFullscreen = true;
    }
    closeTools();
  } catch {
    notice("浏览器未能切换全屏显示");
  }
};

// A movable launcher leaves every point on the remote screen reachable.
let dockDrag = null, dockMoved = false;
toolButton.onpointerdown = (event) => {
  if (!event.isPrimary || event.button !== 0) return;
  const rect = toolButton.getBoundingClientRect();
  dockMoved = false;
  dockDrag = {id: event.pointerId, x: event.clientX, y: event.clientY, offset: event.clientY - rect.top};
  toolButton.setPointerCapture(event.pointerId);
};
toolButton.onpointermove = (event) => {
  if (dockDrag?.id !== event.pointerId) return;
  if (!dockMoved && Math.hypot(event.clientX - dockDrag.x, event.clientY - dockDrag.y) < 7) return;
  dockMoved = true;
  const hud = $("mobile-hud").getBoundingClientRect();
  toolButton.classList.toggle("dock-left", event.clientX < hud.left + hud.width / 2);
  const y = Math.min(1, Math.max(0, (event.clientY - hud.top - dockDrag.offset) / hud.height));
  toolButton.style.setProperty("--dock-y", (y * 100) + "%");
};
toolButton.onlostpointercapture = () => { dockDrag = null; };
toolButton.onclick = (event) => {
  if (!dockMoved || event.detail === 0) openTools();
  dockMoved = false;
};
// 新版协调服务按当前浏览器授权返回 Unix 秒；旧版或过期记录没有待处理请求。
function wakePending(device) {
  return Number.isSafeInteger(device.wakeExpiresAt) && device.wakeExpiresAt > Date.now() / 1000;
}

// 在设备列表旁反馈登记、取消及错误，远控会话不依赖该提示。
function wakeStatus(message) {
  if (message && $("wake-status").textContent !== message) activity(message);
  $("wake-status").textContent = message;
  $("wake-status").hidden = !message;
}

// 注册或取消仅属于当前配对浏览器的请求；重复点击等待同一个服务端响应。
async function changeWake(device, cancel) {
  if (deviceListStale || wakeChanges.has(device.id)) return;
  wakeChanges.add(device.id);
  renderDevices(knownDevices);
  try {
    const result = await request("api/wake", {deviceId: device.id, cancel});
    ++fetchVersion;
    const current = knownDevices.find(d => d.id === device.id);
    if (current) current.wakeExpiresAt = result.pending ? result.expiresAt : 0;
    wakeStatus((device.name || "设备") + (cancel ? " 已取消唤醒请求。" :
      result.pending ? " 已登记唤醒请求，等待手机检查。" : " 刚刚已上线，正在刷新连接状态。"));
  } catch (err) {
    wakeStatus(err.message);
  } finally {
    wakeChanges.delete(device.id);
    renderDevices(knownDevices);
    await refresh();
  }
}

const syncWakeNotifications = setupWakeNotifications($("wake-notify"), $("wake-install"), appBase, request, wakeStatus, refresh);

// 仅对已登记的设备发送一次上线提醒；再次出现离线状态时清除旧提醒。
function updateWakeReadiness(items) {
  for (const id of readyDevices) {
    const current = items.find(device => device.id === id);
    if (current && deviceAvailability(current) === "connectable") continue;
    readyDevices.delete(id);
    wakeStatus(current ? (current.name || "设备") + " 当前无法连接，可在列表中重新登记。" : "");
  }
  for (const device of items) {
    const previous = knownDevices.find(d => d.id === device.id);
    if (!previous?.wakeExpiresAt) continue;
    const connectable = deviceAvailability(device) === "connectable";
    if (!connectable && !wakePending(device)) {
      wakeStatus((device.name || "设备") + " 的唤醒登记已结束，可重新请求。");
      continue;
    }
    if (!connectable || readyDevices.has(device.id)) continue;
    readyDevices.add(device.id);
    wakeStatus((device.name || "设备") + " 已上线，可以选择连接。");
  }
}

function renderDevices(items) {
  knownDevices = items;
  const list = $("devices");
  const rows = document.createDocumentFragment();
  if (!items.length && !deviceListStale) {
    const msg = document.createElement("p");
    msg.textContent = "暂无已配对设备";
    rows.append(msg);
  }
  for (const d of items) {
    if (typeof d.id !== "string") continue;
    const availability = deviceAvailability(d);
    const connectable = availability === "connectable";
    const standby = availability === "wakeable";
    const pending = wakePending(d);
    const b = makeButton("", () => chooseDevice(d));
    b.dataset.deviceId = d.id;
    b.disabled = deviceListStale || !connectable;
    const name = document.createElement("span");
    name.className = "device-name";
    name.textContent = d.name || d.id;
    const state = document.createElement("small");
    state.textContent = availabilityLabel[availability];
    b.append(name, state);
    const row = document.createElement("div");
    row.className = "device-row";
    row.append(b);
    const detail = document.createElement("p");
    detail.className = "device-detail";
    detail.id = "availability-" + d.id;
    b.setAttribute("aria-describedby", detail.id);
    detail.textContent = "手机已连上协调服务。";
    if (!connectable) {
      const label = pending ? "取消唤醒" : standby ? "登记唤醒" : "尝试登记";
      const action = makeButton(label, () => changeWake(d, pending));
      action.className = "wake-action";
      action.disabled = deviceListStale || wakeChanges.has(d.id);
      action.setAttribute("aria-label", label + " " + (d.name || d.id));
      row.append(action);
      detail.textContent = standby && Number.isSafeInteger(d.standbySeenAt) && d.standbySeenAt > 0
        ? "最近待机报告 " + localTime(new Date(d.standbySeenAt * 1000)) + "。"
        : standby ? "近期收到手机的待机信号。" : "近期未收到待机信号，无法确认手机是否关机。";
      if (pending) detail.textContent += " 唤醒登记有效至 " + localTime(new Date(d.wakeExpiresAt * 1000)) + "。";
      action.setAttribute("aria-describedby", detail.id);
    }
    const flows = makeButton("自动化流程与记录", () => automation.open(d));
    flows.className = "automation-link primary";
    flows.setAttribute("aria-label", "自动化流程与记录 · " + (d.name || d.id));
    flows.setAttribute("aria-haspopup", "dialog");
    flows.setAttribute("aria-controls", "automation-panel");
    row.append(detail, flows);
    rows.append(row);
  }
  // 相同结果保留原按钮，后台刷新不会移走键盘焦点或让读屏重复播报。
  if (list.childNodes.length !== rows.childNodes.length ||
      !Array.from(rows.childNodes).every((row, i) => row.isEqualNode(list.childNodes[i]))) {
    list.replaceChildren(rows);
  }
  $("wake-options").hidden = !items.length;
  $("wake-help").hidden = !items.some(wakePending);
}
function setListError(message = "") {
  deviceListStale = Boolean(message);
  document
    .querySelector(".console")
    .classList.toggle("list-unavailable", deviceListStale);
  $("refresh").textContent = deviceListStale ? "重试" : "刷新";
  const error = $("list-error");
  error.hidden = !deviceListStale;
  error.textContent = message;
}
async function refresh() {
  const current = ++fetchVersion;
  try {
    const { devices } = await request("api/devices");
    if (!Array.isArray(devices)) throw Error("设备列表响应不完整");
    const items = devices;
    if (current === fetchVersion) {
      if (deviceListStale) activity("已恢复设备状态刷新");
      const checked = new Date();
      $("devices-checked").dateTime = checked.toISOString();
      $("devices-checked").textContent = "最近刷新 " + localTime(checked);
      $("devices-checked").hidden = false;
      for (const d of items) {
        const previous = knownDevices.find(device => device.id === d.id);
        if (!previous || deviceAvailability(previous) !== deviceAvailability(d))
          activity((d.name || "设备") + " · " + availabilityLabel[deviceAvailability(d)]);
      }
      setListError();
      if (target && !items.some((d) => d.id === target.id)) {
        finish("此设备的授权已失效", "web_auth_revoked");
        put("account-status", "此设备的授权已失效，请在手机上重新配对");
      }
      updateWakeReadiness(items);
      renderDevices(items);
      automation.refreshResults(items);
      void syncWakeNotifications(items.length > 0);
    }
    return items;
  } catch (e) {
    if (current !== fetchVersion) return null;
    const unauthorized = e.status === 401 || e.status === 403;
    if (unauthorized) {
      $("devices-checked").hidden = true;
      setListError();
      if (target || ws || knownDevices.length) {
        finish("浏览器授权已失效", "web_auth_revoked");
        put("account-status", "浏览器授权已失效，请在手机上重新配对");
      }
      readyDevices.clear();
      wakeStatus("");
      renderDevices([]);
      automation.refreshResults([]);
      void syncWakeNotifications(false);
      return null;
    }
    if (!deviceListStale) activity("未能刷新设备状态");
    setListError("未能刷新设备状态。" + (knownDevices.length ? "列表显示上次结果。" : "") + e.message + "。");
    renderDevices(knownDevices);
    return null;
  }
}
$("refresh").onclick = () => void refresh();
const pairInput = $("pair-code"),
  pairForm = $("pair-form");
const pairSubmit = pairForm.querySelector('[type="submit"]');
let legacyMode = false,
  pairing = false,
  autoPairTimer;
async function submitCode() {
  clearTimeout(autoPairTimer);
  if (pairing || (cloudflareOptIn && (!cloudflareOptIn.checked || target))) return;
  const parsed = parsePairCode(pairInput.value);
  if (!parsed) {
    put(
      "account-status",
      legacyMode
        ? "请输入完整的 13 位旧邀请码"
        : "请输入 8 位数字，或粘贴完整的旧邀请码",
    );
    pairInput.focus();
    return;
  }
  pairing = true;
  pairInput.readOnly = true;
  pairSubmit.disabled = true;
  $("pair-format").disabled = true;
  const previousIds = new Set(knownDevices.map((d) => d.id));
  put("account-status", "正在配对…");
  try {
    const response = await request("api/pair", { code: parsed.code });
    pairInput.value = "";
    const device = pairedTarget(response, await refresh(), previousIds);
    activity(device?.name ? device.name + " · 配对成功" : "配对成功");
    if (!device) put("account-status", "配对成功，请刷新列表查看设备状态。");
    else if (deviceAvailability(device) === "wakeable")
      put("account-status", "配对成功，手机正在待机，可在列表中登记唤醒。");
    else if (deviceAvailability(device) === "offline")
      put("account-status", "配对成功，设备当前离线，可尝试登记唤醒。");
    else {
      put("account-status", "配对成功，此浏览器下次可从列表直接连接。");
      chooseDevice(device);
    }
  } catch (err) {
    put("account-status", err.message);
    pairInput.select();
  } finally {
    pairing = false;
    pairInput.readOnly = false;
    pairSubmit.disabled = false;
    $("pair-format").disabled = false;
  }
}
pairForm.onsubmit = (event) => {
  event.preventDefault();
  void submitCode();
};
function schedulePair(event) {
  clearTimeout(autoPairTimer);
  if (pairing || event?.isComposing) return;
  const parsed = parsePairCode(pairInput.value);
  if (parsed && (!legacyMode || parsed.format === "legacy")) {
    autoPairTimer = setTimeout(() => void submitCode(), 250);
  }
}
pairInput.addEventListener("input", schedulePair);
pairInput.addEventListener("compositionend", schedulePair);
$("pair-format").onclick = () => {
  clearTimeout(autoPairTimer);
  legacyMode = !legacyMode;
  pairInput.value = "";
  pairInput.inputMode = legacyMode ? "text" : "numeric";
  pairInput.placeholder = legacyMode ? "13 位邀请码" : "8 位数字";
  $("pair-label").textContent = legacyMode
    ? "手机上的旧邀请码"
    : "手机上的 8 位配对码";
  $("pair-format").textContent = legacyMode ? "使用数字配对码" : "使用旧邀请码";
  put("account-status", "");
  pairInput.focus();
};
try {
  localStorage.removeItem("remote.directOnly");
  relaySwitch.checked = !directTest && localStorage.getItem("remote.relayOnly") === "1";
} catch {}
relaySwitch.disabled = directTest;
relaySwitch.onchange = () => {
  try {
    localStorage.setItem("remote.relayOnly", relaySwitch.checked ? "1" : "0");
  } catch {}
};
function send(message) {
  if (ws?.readyState !== WebSocket.OPEN) throw Error("协调服务连接已断开");
  ws.send(JSON.stringify(message));
}
// 本轮直接中继从用户选择设备开始计时，中途重连、收齐候选或收到 ready 均不重新计时。
function beginRelayDeadline() {
  clearTimeout(relayDeadlineTimer);
  relayDeadline = performance.now() + 15000;
  relayGateNegotiated = false;
  function check() {
    if (relayDeadline && !expireRelay())
      relayDeadlineTimer = setTimeout(check, Math.max(1, Math.ceil(relayDeadline - performance.now())));
  }
  relayDeadlineTimer = setTimeout(check, 15000);
}
function clearRelayDeadline() {
  clearTimeout(relayDeadlineTimer);
  relayDeadline = 0;
  relayGateNegotiated = false;
}
// 后台标签页的定时器可能延迟；恢复执行时按同一个单调时钟复核。
function expireRelay() {
  if (!relayDeadline || performance.now() < relayDeadline) return false;
  let stage = "等待协调服务建立会话";
  if (peer) {
    if (!peer.connected) stage = "等待双方中继候选及 ICE 连通";
    else if (!controlsReady) stage = "等待控制通道";
    else stage = "等待首帧";
  }
  finish("中继连接已到 15 秒期限 · " + stage, "web_relay_deadline");
  return true;
}
// 只有 ICE、控制通道与首帧同时就绪才完成这一轮中继连接。
function completeRelayStartup() {
  if (!peer?.gateStarting || !peer.connected || !controlsReady || !recovery?.presentations) return;
  if (expireRelay()) return;
  peer.gateStarting = false;
  clearRelayDeadline();
  showConnectedFrame();
}
function chooseDevice(d) {
  if (deviceListStale || deviceAvailability(d) !== "connectable") return;
  if (cloudflareOptIn && (!cloudflareOptIn.checked || target)) return;
  if (target?.id === d.id) return;
  if (target) finish("会话已切换", "web_switch_device");
  if (!directTest && relaySwitch.checked) beginRelayDeadline();
  $("session-result").hidden = true;
  target = d;
  automation.watch(d);
  restoreQuality();
  activity((d.name || "设备") + " · " + (directTest ? "开始直连诊断" : relaySwitch.checked ? "开始中继连接" : "开始自动连接"));
  updateCloudflareConsent();
  if (directTest) {
    directReport = new DirectCheck();
    directReport.cloudflareProbe = Boolean(cloudflareOptIn?.checked);
    directReport.startedAt = performance.now();
    renderDirectReport(directReport);
    $("direct-report").open = false;
    $("copy-report").disabled = false;
    put("copy-feedback", "");
  }
  lastVideoReconnect = -Infinity;
  desired = d;
  document.body.classList.add("active");
  document.querySelector(".workspace").hidden = false;
  retry = 0;
  relaySwitch.disabled = true;
  $("disconnect").disabled = false;
  put("active-device", d.name || d.id);
  notice("");
  openSocket();
}
function openSocket() {
  clearTimeout(retryTimer);
  if (!desired || expireRelay()) return;
  attemptStartedAt = performance.now();
  if (!directTest && relaySwitch.checked && !relayDeadline) beginRelayDeadline();
  if (!window.isSecureContext || !window.RTCPeerConnection) {
    finish("需要使用受信任的 HTTPS 页面或本机 localhost", "web_unsupported");
    return;
  }
  status("正在联系协调服务");
  const signalUrl = new URL("ws", appBase);
  if (!directTest && relaySwitch.checked) signalUrl.searchParams.set("relayGate", "1");
  signalUrl.protocol = signalUrl.protocol === "https:" ? "wss:" : "ws:";
  const sock = new WebSocket(signalUrl);
  ws = sock;
  let chain = Promise.resolve();
  sessionTimer = setTimeout(() => {
    if (ws === sock) sock.close(4001, "web_signal_timeout");
  }, 15000);
  sock.onopen = () => {
    if (ws !== sock || !target || expireRelay()) return;
    lastPong = Date.now();
    clearTimeout(sessionTimer);
    send({
      type: "connect",
      deviceId: target.id,
      directOnly: directTest,
      ...(!directTest && relaySwitch.checked ? {relayOnly: true} : {}),
    });
    status("等待设备响应");
    setSessionTimeout(50000, "设备未响应");
    clearInterval(heartbeat);
    heartbeat = setInterval(() => {
      if (ws !== sock || sock.readyState !== WebSocket.OPEN) return;
      if (Date.now() - lastPong > 70000) {
        sock.close(4001, "web_signal_heartbeat");
        return;
      }
      send({ type: "ping" });
    }, 20000);
  };
  sock.onmessage = (e) => {
    chain = chain
      .then(async () => {
        if (ws !== sock || expireRelay()) return;
        const m = JSON.parse(e.data);
        await handleSignal(m);
      })
      .catch((e) => {
        if (ws !== sock) return;
        if (relayGateNegotiated) {
          peer?.noteStartupIssue(5);
          status("中继信令暂未就绪，等待本轮连接结果");
        } else finish("会话失败 · " + e.message, "web_signal_error");
      });
  };
  sock.onclose = event => {
    if (ws === sock) reconnect("协调连接已中断", event.reason === "web_signal_heartbeat" ?
      "web_signal_heartbeat" : event.reason === "web_signal_timeout" ? "web_signal_timeout" : "web_signal_closed");
  };
  sock.onerror = () => {
    if (ws === sock) {
      peer?.noteStartupIssue(4);
      status("协调服务暂不可达");
    }
  };
}
function setSessionTimeout(ms, reason, code = "web_signal_timeout") {
  clearTimeout(sessionTimer);
  sessionTimer = setTimeout(() => finish(reason, code), ms);
}
function closeLocal(code = "web_other") {
  cancelShutdown();
  $("shutdown").disabled = true;
  if (pendingText) finishText("连接已断开，发送结果未知。请先核对手机上的文字。");
  else put("text-status", "");
  composing = false;
  clearTimeout(sessionTimer);
  clearInterval(heartbeat);
  clearInterval(metricTimer);
  if (frameCallback) video.cancelVideoFrameCallback(frameCallback);
  frameCallback = 0;
  if (moveFrame) cancelAnimationFrame(moveFrame);
  moveFrame = 0;
  releasePointers();
  recovery = null;
  recoveryQuality = false;
  const saved = peer;
  peer = null;
  if (transfer) {
    transfer.dispose();
    transfer = null;
  }
  saved?.close();
  controlsReady = false;
  display = null;
  previousVideo = null;
  pathMode = null;
  seq = 0;
  networkGrade = "normal";
  badSamples = 0;
  goodSamples = 0;
  severeSamples = 0;
  scrolling = false;
  motion.clear();
  videoTarget = 700000;
  videoMeasured = 0;
  advertisedBudget = null;
  video.srcObject = null;
  $("screen-empty").hidden = false;
  $("controls").disabled = true;
  $("scope").value = "";
  $("apps").replaceChildren();
  $("file-list").replaceChildren();
  $("upload").value = "";
  $("save-file").hidden = true;
  for (const id of ["route", "fps", "bitrate", "rtt"]) put(id, "—");
  if (ws) {
    const old = ws;
    ws = null;
    old.close(1000, code);
  }
}
function endPeer(reason) {
  if (peer && !peer.remoteEnded && ws?.readyState === WebSocket.OPEN) {
    try {
      peer.flushRelayStats();
      send({ type: "end", sessionId: peer.id, reason });
    } catch {}
  }
}
function finish(reason, code = "web_other") {
  clearRelayDeadline();
  clearTimeout(retryTimer);
  const hadSession = Boolean(target);
  desired = null;
  target = null;
  automation.watch(null);
  if (cloudflareOptIn) {
    cloudflareOptIn.checked = false;
    updateCloudflareConsent();
  }
  if (directReport) {
    const report = directReport;
    report.ended = true;
    $("direct-report").open = true;
    if (peer) {
      const ice = peer.pc.iceConnectionState;
      report.ice = ice;
      void peer.pc.getStats().then(stats => {
        report.stats(stats, ice);
        renderDirectReport(report);
      }).catch(() => {});
    }
    renderDirectReport(report);
  }
  endPeer(code);
  closeLocal(code);
  closeTools();
  if (sessionFullscreen && document.fullscreenElement) void document.exitFullscreen().catch(() => {});
  document.body.classList.remove("active");
  document.querySelector(".workspace").hidden = true;
  relaySwitch.disabled = directTest;
  $("disconnect").disabled = true;
  status(reason);
  put("session-result", reason);
  $("session-result").hidden = false;
  put("active-device", "控制会话");
  // 远控画面只拉取精简状态。回到设备页后补齐会话期间结束的各次运行。
  if (hadSession && code !== "web_auth_revoked") automation.refreshResults(knownDevices);
}
function reconnect(reason, code = "web_other") {
  if (!desired || expireRelay()) return;
  if (peer?.shutdownId && !peer.shutdownRejected) return finish("关机指令已发送，设备连接已断开", "web_shutdown");
  if (directTest) return finish(reason, code);
  if (peer?.relayGate && !relayDeadline) beginRelayDeadline();
  endPeer(code);
  closeLocal(code);
  retry++;
  if (retry > 5) {
    if (relayDeadline) { status("等待本轮中继连接截止"); return; }
    finish("自动重连已超时，可重新选择设备", "web_reconnect_limit");
    return;
  }
  const delay = Math.min(12000, 1000 * 2 ** (retry - 1));
  status(reason + "，" + Math.round(delay / 1000) + " 秒后重试");
  clearTimeout(retryTimer);
  retryTimer = setTimeout(openSocket, delay);
}
$("disconnect").onclick = () => finish("已主动断开", "web_user_disconnect");
function networkChanged() {
  cancelShutdown();
  if (!desired) return;
  if (directTest) return finish("网络已切换，请在新网络重新选择设备", "web_network_change");
  $("scope").value = "";
  if (peer && ws?.readyState === WebSocket.OPEN) {
    void peer.restartForNetworkChange().catch(() => reconnect("网络已切换", "web_network_change"));
    return;
  }
  if (!peer && ws?.readyState !== WebSocket.OPEN) {
    closeLocal("web_network_change");
    openSocket();
  }
}
window.addEventListener("online", networkChanged);
window.addEventListener("offline", () => cancelShutdown());
let connectionType = navigator.connection?.type;
navigator.connection?.addEventListener("change", () => {
  const next = navigator.connection.type;
  if (next && next !== connectionType) {
    connectionType = next;
    networkChanged();
  }
});
window.addEventListener("pagehide", () => {
  if (target) finish("已离开控制页", "web_pagehide");
});

async function handleSignal(m) {
  if (m.type === "pong") {
    lastPong = Date.now();
    return;
  }
  if (m.type === "error") {
    if (m.code === "device_offline" && retry > 0) {
      reconnect("等待手机重新上线", "web_remote_end");
      return;
    }
    const reason = explain(m.code || m.message || "连接被拒绝");
    // 授权、设备状态和中继配额已有明确结论；其余启动期信令错误由本轮统一截止裁决。
    if (relayGateNegotiated && !["unpaired","forbidden","revoked","authorization_expired","device_offline",
      "device_busy","relay_denied","relay_unavailable","relay_busy","rate_limit","invalid_origin",
      "local_unlock_required","wake_failed","wake_timeout","capture_permission","capture_bind","capture_mirror"].includes(m.code)) {
      peer?.noteStartupIssue(5);
      status("中继信令暂未就绪，等待本轮连接结果");
      return;
    }
    finish(reason, ["revoked","authorization_expired","unpaired","forbidden"].includes(m.code) ? "web_auth_revoked" : "web_signal_error");
    put("account-status", reason);
    return;
  }
  if (m.type === "session") {
    if (
      peer ||
      !target ||
      m.deviceId !== target.id ||
      typeof m.sessionId !== "string"
    )
      return;
    if (!directTest && relaySwitch.checked && m.relayOnly !== true)
      throw Error("协调服务不支持直接使用中继");
    if (relayDeadline && m.relayGate === true && m.relayOnly === true) {
      relayGateNegotiated = true;
      clearTimeout(sessionTimer);
    } else clearRelayDeadline();
    let p;
    recovery = new VideoRecovery();
    const session = directReport?.cloudflareProbe
      ? {...m, iceServers: [...(m.iceServers || []), {urls: "stun:stun.cloudflare.com:3478"}]}
      : m;
    p = new PeerSession(session, send, {
      track: (stream) => {
        if (peer !== p) return;
        video.srcObject = stream;
        watchPresentation(p, stream);
        void video.play().catch((err) => {
          if (
            peer === p &&
            video.srcObject === stream &&
            err.name === "NotAllowedError"
          )
            status("轻触画面以播放");
        });
      },
      controlOpen: () => {
        if (peer !== p || expireRelay()) return;
        controlsReady = true;
        if (directReport) directReport.control = true;
        clearTimeout(sessionTimer);
        $("controls").disabled = !recovery.presentations || (p.gateStarting && !p.connected);
        if (recovery.presentations) retry = 0;
        nextHealthPoll = 0;
        missedHealth = 0;
        sendQuality();
        status(recovery.presentations ? "画面和控制已连接" : "控制已连接，正在等待首帧");
        checkVideo(p);
        completeRelayStartup();
      },
      controlClose: () => {
        if (peer !== p) return;
        if (p.gateStarting) {
          controlsReady = false;
          $("controls").disabled = true;
          p.noteStartupIssue(3);
          status("控制通道暂未打开，等待本轮中继连接");
        } else reconnect("控制通道已关闭", "web_control_closed");
      },
      status: (msg) => {
        if (peer === p) status(msg);
      },
      fail: (msg) => {
        if (peer === p) finish(msg, "web_media_timeout");
      },
      recover: () => {
        if (peer === p) reconnect("正在恢复网络", "web_ice_failed");
      },
      message: (m) => {
        if (peer === p) deviceMessage(m);
      },
    }, directReport);
    peer = p;
    p.pc.addEventListener("iceconnectionstatechange", () => {
      if (p !== peer) return;
      if (!p.connected) cancelShutdown();
      updateShutdownButton();
      completeRelayStartup();
    });
    transfer = new FileTransfer(p.file, {
      relay: () => pathMode !== "direct",
      budget: () =>
        recoveryQuality ? 0 : fileBudget(pathMode, videoTarget, videoMeasured, networkGrade),
      inputBusy: () => Date.now() - lastInput < 200,
      busy: (v) => {
        $("cancel-file").disabled = !v;
        $("upload").disabled = v;
        $("list-files").disabled = v;
      },
      status: (msg) => put("file-status", msg),
      list: renderFiles,
      save: (url, name) => {
        const a = $("save-file");
        a.hidden = !url;
        if (url) {
          a.href = url;
          a.download = name;
        } else {
          a.removeAttribute("href");
        }
      },
    });
    status(p.relayGate ? "正在申请中继，等待手机准备" : "等待手机准备画面");
    if (p.relayGate) {
      startMetricTimer(p);
      await p.start();
    }
    return;
  }
  if (!peer || m.sessionId !== peer.id) return;
  switch (m.type) {
    case "ready":
      if (peer.relayGate) {
        status("手机已准备，等待双方中继候选及连接");
        return;
      }
      setSessionTimeout(directTest ? 65000 : 45000, "未收到可用的首帧和控制通道", "web_media_timeout");
      status(peer.relayOnly ? "正在连接中继" : "正在尝试直连");
      const current = peer;
      await current.start();
      if (peer === current) startMetricTimer(current);
      break;
    case "answer":
      if (peer.gateStarting) activity("双方中继候选已就绪，开始连通性检查");
      await peer.answer(m.sdp);
      break;
    case "candidate":
      await peer.addCandidate(m.candidate);
      break;
    case "relay":
      await peer.allowRelay(m.iceServers);
      break;
    case "end":
      peer.remoteEnded = true;
      if (m.reason === "peer_disconnected" || m.reason === "device_reconnected" ||
          (peer.gateStarting && m.reason === "peer_ended"))
        reconnect(explain(m.reason), "web_remote_end");
      else {
        finish(explain(m.reason || "设备已结束会话"), "web_remote_end");
        if (m.reason === "revoked" || m.reason === "authorization_expired")
          put("account-status", explain(m.reason) + "，请在手机上重新配对");
      }
      void refresh();
      break;
  }
}
// 每次会话只启动一份统计采样，旧协商 Promise 完成时不能操作下一次会话。
function startMetricTimer(current) {
  clearInterval(metricTimer);
  metricTimer = setInterval(() => {
    if (peer !== current || expireRelay()) return;
    checkVideo(current);
    void updateMetrics().catch(() => {});
  }, 1000);
}
function command(obj) {
  if (!peer || !controlsReady) throw Error("当前没有活动控制会话");
  if (!recovery?.presentations) throw Error("正在等待手机画面");
  peer.command(obj);
  lastInput = Date.now();
  if (["key", "touch", "text", "app"].includes(obj.type)) recovery.input(performance.now());
}
function action(obj) {
  command({ ...obj, id: crypto.randomUUID() });
}
const shutdownDialog = $("shutdown-dialog");
let pendingShutdown = null;
function updateShutdownButton() {
  $("shutdown").disabled = !peer?.supportsShutdown || !peer.connected || Boolean(peer.shutdownId);
  $("shutdown").title = peer?.supportsShutdown ? "" : "需要支持远程关机的被控端和 Root 授权";
}
function cancelShutdown() {
  clearTimeout(pendingShutdown?.timer);
  pendingShutdown = null;
  if (shutdownDialog.open) shutdownDialog.close();
}
function shutdownIsCurrent(request) {
  return request && request === pendingShutdown && request.peer === peer && request.deviceId === target?.id &&
    request.channel === peer.control && request.channel.readyState === "open" && peer.connected &&
    peer.supportsShutdown && !peer.shutdownId && controlsReady && recovery?.presentations &&
    ws?.readyState === WebSocket.OPEN && !document.hidden && shutdownDialog.open;
}
$("shutdown").onclick = () => {
  if (!peer?.supportsShutdown || !peer.connected || peer.shutdownId || !target || pendingShutdown) return;
  pendingShutdown = {peer, deviceId: target.id, channel: peer.control};
  put("shutdown-title", "关闭「" + (target.name || target.id) + "」的电源？");
  put("shutdown-message", "确认后开始 5 秒倒计时。设备关机后，需要重新开机才能连接。");
  put("shutdown-cancel", "取消");
  $("shutdown-confirm").hidden = false;
  shutdownDialog.showModal();
  $("shutdown-cancel").focus();
};
$("shutdown-cancel").onclick = cancelShutdown;
shutdownDialog.addEventListener("cancel", (event) => { event.preventDefault(); cancelShutdown(); });
shutdownDialog.addEventListener("close", () => { if (!shutdownDialog.open) cancelShutdown(); });
$("shutdown-confirm").onclick = () => {
  const request = pendingShutdown;
  if (!shutdownIsCurrent(request)) return cancelShutdown();
  if (request.deadline !== undefined) return;
  request.deadline = performance.now() + 5000;
  $("shutdown-confirm").hidden = true;
  put("shutdown-cancel", "取消关机");
  $("shutdown-cancel").focus();
  function tick() {
    if (pendingShutdown !== request) return;
    if (!shutdownIsCurrent(request)) return cancelShutdown();
    const remaining = request.deadline - performance.now();
    if (remaining > 0) {
      const seconds = Math.ceil(remaining / 1000);
      put("shutdown-message", seconds + " 秒后发送关机指令");
      request.timer = setTimeout(tick, Math.ceil(remaining - (seconds - 1) * 1000));
      return;
    }
    try {
      const id = crypto.randomUUID();
      command({type: "shutdown", id});
      request.peer.shutdownId = id;
      notice("关机指令已发送");
    } catch (error) {
      notice(error.message);
    } finally {
      cancelShutdown();
      updateShutdownButton();
    }
  }
  tick();
};
function deviceMessage(m) {
  if (m.type === "capabilities") {
    peer.supportsShutdown = m.shutdown === true;
    if (!peer.supportsShutdown) cancelShutdown();
    updateShutdownButton();
  } else if (m.type === "result" && peer.shutdownId && m.id === peer.shutdownId) {
    peer.shutdownRejected = m.ok !== true;
    notice(peer.shutdownRejected ? (m.message || "手机未能确认关机") + "。可重新连接后手动重试。" : "手机已接受关机指令");
  } else if (m.type === "result" && typeof m.id === "string" && m.id.startsWith("text-")) {
    if (m.id === pendingText?.id) {
      const accepted = m.ok === true;
      if (accepted && !pendingText.edited && $("text").value === pendingText.value && !composing)
        $("text").value = "";
      finishText(m.message || (accepted ? "手机已确认输入。" : "手机未能输入文字。"));
    }
  } else if (m.type === "video-health") {
    missedHealth = 0;
    if (!document.hidden && recovery?.observeSender(m.sourceChanges, m.encodedFrames, performance.now()))
      showConnectedFrame();
  } else if (m.type === "result" && ["video-refresh","video-health"].includes(m.id)) {
    // Earlier app versions can return "unknown command" for the optional diagnostics.
    return;
  } else if (m.type === "display") {
    if (
      !Number.isFinite(m.width) ||
      !Number.isFinite(m.height) ||
      m.width <= 0 ||
      m.height <= 0 ||
      !Number.isSafeInteger(m.generation)
    )
      return;
    if (display && m.generation !== display.generation) releasePointers();
    display = { width: m.width, height: m.height, generation: m.generation };
  } else if (m.type === "apps")
    renderApps(Array.isArray(m.items) ? m.items : []);
  else if (m.type === "result" && (!m.ok || m.message))
    notice(m.message || (m.ok ? "已完成" : "操作失败"));
}
function rowItem(primary, secondary) {
  const row = document.createElement("div");
  row.className = "item";
  const name = document.createElement("div");
  name.textContent = primary;
  const detail = document.createElement("small");
  detail.textContent = secondary;
  name.append(detail);
  const buttons = document.createElement("div");
  buttons.className = "actions";
  row.append(name, buttons);
  return { row, buttons };
}
function renderApps(items) {
  const list = $("apps");
  list.replaceChildren();
  if (!items.length) {
    list.textContent = "设备未返回应用";
    return;
  }
  for (const a of items) {
    if (typeof a.packageName !== "string") continue;
    const { row, buttons } = rowItem(
      a.label || a.packageName,
      a.packageName + " · " + (a.state || "状态未知"),
    );
    for (const [type, label] of [
      ["launch", "启动"],
      ["close", "关闭"],
      ["forceStop", "强停"],
    ]) {
      buttons.append(
        makeButton(label, () => {
          if (
            type === "forceStop" &&
            !confirm("强制停止 " + (a.label || a.packageName) + "？")
          )
            return;
          action({ type: "app", action: type, packageName: a.packageName });
        }),
      );
    }
    list.append(row);
  }
}
function renderFiles(items) {
  const list = $("file-list");
  list.replaceChildren();
  if (!items.length) {
    list.textContent = "共享目录中没有可传输文件";
    return;
  }
  for (const f of items) {
    if (!validName(f.name)) continue;
    const { row, buttons } = rowItem(
      f.name,
      Number.isFinite(f.size) ? Math.ceil(f.size / 1024) + " KiB" : "大小未知",
    );
    buttons.append(makeButton("下载", () => transfer.get(f.name)));
    list.append(row);
  }
}
$("list-apps").onclick = wrap(() => action({ type: "apps" }));
$("list-files").onclick = wrap(
  () => transfer.list(),
  (msg) => put("file-status", msg),
);
$("upload").onchange = wrap(
  (e) => {
    const file = e.target.files[0];
    if (file) transfer.upload(file);
    e.target.value = "";
  },
  (msg) => put("file-status", msg),
);
$("cancel-file").onclick = () => transfer?.abort();
for (const b of document.querySelectorAll("[data-key]"))
  b.onclick = wrap(() => action({ type: "key", key: b.dataset.key }));
function finishText(message) {
  clearTimeout(pendingText?.timer);
  pendingText = null;
  $("send-text").disabled = false;
  put("text-status", message);
}
$("text").oninput = () => {
  if (pendingText) pendingText.edited = true;
  else put("text-status", "");
};
$("text").addEventListener("compositionstart", () => {
  composing = true;
});
$("text").addEventListener("compositionend", () => {
  composing = false;
});
$("text").onkeydown = (e) => {
  if (e.key === "Enter" && (e.isComposing || e.keyCode === 229 || composing))
    e.preventDefault();
};
$("text-form").onsubmit = (e) => {
  e.preventDefault();
  const value = $("text").value;
  if (composing || !value || pendingText) return;
  try {
    const id = "text-" + crypto.randomUUID();
    command({ type: "text", text: value, id });
    const timer = setTimeout(() => finishText("未收到输入确认。请先核对手机上的文字。"), 15000);
    pendingText = { id, value, timer, edited: false };
    $("send-text").disabled = true;
    put("text-status", "等待手机确认…");
  } catch (err) {
    finishText(err.message);
  }
};
video.onkeydown = (e) => {
  if (e.ctrlKey || e.metaKey || e.altKey || e.isComposing || !controlsReady)
    return;
  const keys = {
    Escape: "BACK",
    Home: "HOME",
    Backspace: "BACKSPACE",
    Enter: "ENTER",
  };
  if (!keys[e.key] && [...e.key].length !== 1) return;
  e.preventDefault();
  try {
    action(
      keys[e.key]
        ? { type: "key", key: keys[e.key] }
        : { type: "text", text: e.key },
    );
  } catch (err) {
    notice(err.message);
  }
};
function updateVideoRatio() {
  if (video.videoWidth && video.videoHeight)
    video.style.setProperty("--video-ratio", video.videoWidth / video.videoHeight);
}
video.addEventListener("resize", updateVideoRatio);
function presented() {
  if (!recovery || !video.srcObject || !video.videoWidth) return;
  if (!recovery.presentations) {
    activity("首帧已显示 · 本次连接耗时 " + ((performance.now() - attemptStartedAt) / 1000).toFixed(1) + " 秒");
    peer?.relayEvent("first-frame");
  }
  if (directReport && directReport.firstFrame === null) {
    directReport.firstFrame = (performance.now() - directReport.startedAt) / 1000;
    renderDirectReport(directReport);
  }
  const recovered = !recovery.presentations || recovery.attempts > 0;
  const confirmed = recovery.presented();
  completeRelayStartup();
  $("screen-empty").hidden = true;
  if (confirmed && recovered) showConnectedFrame();
}
function showConnectedFrame() {
  if (!controlsReady || peer?.gateStarting) return;
  $("controls").disabled = false;
  retry = 0;
  status("画面和控制已连接");
}
function watchPresentation(p, stream) {
  if (!video.requestVideoFrameCallback) return;
  if (frameCallback) video.cancelVideoFrameCallback(frameCallback);
  function frame() {
    frameCallback = 0;
    if (p !== peer || video.srcObject !== stream) return;
    presented();
    frameCallback = video.requestVideoFrameCallback(frame);
  }
  frameCallback = video.requestVideoFrameCallback(frame);
}
video.onloadeddata = () => {
  updateVideoRatio();
  if (video.videoWidth) $("screen-empty").hidden = true;
  if (!video.requestVideoFrameCallback) presented();
};
function checkVideo(p) {
  if (!controlsReady || !recovery || document.hidden || !p.connected ||
      p.control.readyState !== "open" || p.control.bufferedAmount > 64 * 1024) return;
  const now = performance.now();
  if (now >= nextHealthPoll) {
    p.command({type:"video-health", id:"video-health"});
    nextHealthPoll = now + (++missedHealth >= 3 ? 15000 : 2000);
  }
  const request = recovery.next(now);
  if (recoveryQuality !== (now < recovery.lowUntil)) {
    recoveryQuality = now < recovery.lowUntil;
    sendQuality();
  }
  if (!request) return;
  if (request === "restart" && now - lastVideoReconnect >= 30000) {
    if (p.gateStarting) return;
    lastVideoReconnect = now;
    reconnect("画面仍未恢复，正在重建连接", "web_video_recover");
    return;
  }
  if (request === "restart") return;
  if (video.srcObject && recovery.decodingWithoutRender) {
    if (request === "rebind") {
      const stream = video.srcObject;
      video.srcObject = null;
      video.srcObject = stream;
      watchPresentation(p, stream);
    }
    void video.play().catch(() => {});
  }
  status(request === "rebind" ? "正在重新准备视频采集" : "正在请求可解码的视频关键帧");
  p.command({type:"video-refresh", id:"video-refresh", rebind:request === "rebind"});
}
document.addEventListener("visibilitychange", () => {
  if (!recovery) return;
  recovery.suspend();
  if (!document.hidden && controlsReady && video.srcObject) {
    void video.play().catch(() => {});
    if (peer?.connected && peer.control.readyState === "open" && peer.control.bufferedAmount < 65536)
      peer.command({type:"video-refresh", id:"video-refresh", rebind:false});
    nextHealthPoll = 0;
  }
});
function touch(id, action, position) {
  if (!display || !position) return;
  command({
    type: "touch",
    action,
    pointerId: id,
    x: position.x,
    y: position.y,
    generation: display.generation,
    seq: ++seq,
  });
  const now = performance.now();
  if (action === "down") motion.start(id, position, now);
  else if (action === "move") motion.move(id, position, now);
  else motion.end(id);
}
function releasePointers() {
  pendingMoves.clear();
  for (const [id, pos] of pointers) {
    try {
      touch(id, "cancel", pos);
    } catch {}
  }
  pointers.clear();
}
function flushMoves() {
  moveFrame = 0;
  for (const [id, pos] of pendingMoves)
    try {
      touch(id, "move", pos);
    } catch (e) {
      notice(e.message);
    }
  pendingMoves.clear();
}
function handlePointer(e) {
  if (!peer || !controlsReady || !display || !video.videoWidth) return;
  if (
    Math.abs(
      Math.log(
        video.videoWidth / video.videoHeight / (display.width / display.height),
      ),
    ) > 0.13
  )
    return;
  const down = e.type === "pointerdown",
    id = e.pointerId;
  if (down && e.pointerType === "mouse" && e.button !== 0) return;
  if (!down && !pointers.has(id)) return;
  const pos = videoPoint(
    video.getBoundingClientRect(),
    video.videoWidth,
    video.videoHeight,
    e.clientX,
    e.clientY,
    !down,
  );
  if (!pos) return;
  e.preventDefault();
  try {
    if (down) {
      if (pointers.size >= 10) return;
      video.focus({ preventScroll: true });
      video.setPointerCapture(id);
      pointers.set(id, pos);
      touch(id, "down", pos);
    } else if (e.type === "pointermove") {
      pointers.set(id, pos);
      pendingMoves.set(id, pos);
      if (!moveFrame) moveFrame = requestAnimationFrame(flushMoves);
    } else {
      if (pendingMoves.has(id)) {
        touch(id, "move", pendingMoves.get(id));
        pendingMoves.delete(id);
      }
      touch(id, e.type === "pointerup" ? "up" : "cancel", pos);
      pointers.delete(id);
    }
  } catch (err) {
    notice(err.message);
  }
}
for (const event of [
  "pointerdown",
  "pointermove",
  "pointerup",
  "pointercancel",
  "lostpointercapture",
])
  video.addEventListener(event, handlePointer);
video.oncontextmenu = (e) => e.preventDefault();
video.onclick = () => {
  if (video.paused && video.srcObject) void video.play().catch(() => {});
};
window.addEventListener("blur", releasePointers);
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    cancelShutdown();
    releasePointers();
  }
  else void refresh();
});
const qualityForm = $("quality-form");
function qualityKey() {
  return "remote.quality:" + appBase.pathname + ":" + target.id;
}
function readQualityForm() {
  return {
    longEdge: $("edge").valueAsNumber,
    fps: $("quality-fps").valueAsNumber,
    bitrate: $("quality-rate").valueAsNumber * 1000,
  };
}
function fillQualityForm(quality) {
  $("edge").value = quality.longEdge;
  $("quality-fps").value = quality.fps;
  $("quality-rate").value = quality.bitrate / 1000;
}
function automaticProfile() {
  return profiles[(pathMode || (relaySwitch.checked ? "relay" : "direct"))];
}
function restoreQuality() {
  userQuality = null;
  try {
    const saved = JSON.parse(localStorage.getItem(qualityKey()));
    if (saved && [saved.longEdge, saved.fps, saved.bitrate].every(Number.isInteger)) {
      fillQualityForm(saved);
      if (qualityForm.checkValidity()) userQuality = readQualityForm();
    }
  } catch {}
  fillQualityForm(userQuality || automaticProfile());
  put("quality-target", "");
}
function sendQuality() {
  if (!controlsReady) return;
  const mode = pathMode || (peer.relaySupplied ? "relay" : "direct");
  const effective = effectiveQuality(
    mode,
    userQuality,
    networkGrade,
    scrolling,
  );
  if (recoveryQuality) {
    // Keep capture dimensions stable while recovering the decoder.
    effective.bitrate = Math.min(effective.bitrate, 300000);
    effective.fps = Math.min(effective.fps, 8);
  }
  videoTarget = effective.bitrate;
  const budget = recoveryQuality ? 0 : fileBudget(mode, videoTarget, videoMeasured, networkGrade);
  advertisedBudget = budget;
  const message = { type: "quality", ...effective, path: mode };
  if (Number.isFinite(budget)) message.fileMaxBps = budget;
  peer.command(message);
  put("quality-target", (userQuality ? "手动画质" : "自动画质") +
    ` · 当前下发：长边 ${effective.longEdge} px，${effective.fps} fps，${effective.bitrate / 1000} kbps`);
}
qualityForm.onsubmit = (e) => {
  e.preventDefault();
  if (!target || !qualityForm.reportValidity()) return;
  userQuality = readQualityForm();
  applyQualityPreference();
};
$("quality-auto").onclick = () => {
  if (!target) return;
  userQuality = null;
  fillQualityForm(automaticProfile());
  applyQualityPreference();
};
function applyQualityPreference() {
  let result = userQuality ? "已为此设备保存画质" : "已恢复自动画质";
  try {
    if (userQuality) localStorage.setItem(qualityKey(), JSON.stringify(userQuality));
    else localStorage.removeItem(qualityKey());
  } catch {
    result = "本次选择仅在当前会话生效，浏览器存储不可用";
  }
  try {
    sendQuality();
    notice(result);
  } catch (err) {
    notice(result + "。下发失败：" + err.message);
  }
}
async function updateMetrics() {
  const p = peer;
  if (!p) return;
  const stats = await p.pc.getStats();
  if (peer !== p) return;
  p.observeRelayStats(stats);
  const m = readMetrics(stats, previousVideo, $("scope").value);
  if (directReport) {
    directReport.stats(stats, p.pc.iceConnectionState);
    renderDirectReport(directReport);
  }
  if (!document.hidden && controlsReady && recovery) {
    if (!video.requestVideoFrameCallback && m.video?.framesDecoded > previousVideo?.framesDecoded &&
        !video.paused && video.readyState >= 2) presented();
    recovery.observeInbound(m.video, performance.now());
  }
  previousVideo = m.video;
  p.observePath(m.mode);
  put("route", m.path);
  put("fps", Number.isFinite(m.fps) ? Math.round(m.fps) + " fps" : "—");
  put(
    "bitrate",
    Number.isFinite(m.bps) && m.bps >= 0
      ? Math.round(m.bps / 1000) + " kbps"
      : "—",
  );
  put("rtt", Number.isFinite(m.rtt) ? Math.round(m.rtt) + " ms" : "—");
  const oldGrade = networkGrade,
    oldScrolling = scrolling;
  if (Number.isFinite(m.bps) && m.bps >= 0) videoMeasured = m.bps;
  if (m.rtt !== null || m.loss !== null) {
    if (m.rtt > 350 || m.loss >= 0.05) {
      badSamples++;
      goodSamples = 0;
    } else {
      goodSamples++;
      badSamples = 0;
    }
    if (m.rtt > 650 || m.loss >= 0.12) severeSamples++;
    else severeSamples = 0;
    if (severeSamples >= 2) networkGrade = "poor";
    else if (badSamples >= 3 && networkGrade !== "poor")
      networkGrade = m.rtt > 480 || m.loss >= 0.08 ? "weaker" : "weak";
    if (goodSamples >= 10) networkGrade = "normal";
  }
  scrolling =
    networkGrade === "normal" &&
    goodSamples >= 3 &&
    performance.now() < motion.until;
  const currentBudget = recoveryQuality ? 0 : fileBudget(
    m.mode || pathMode,
    videoTarget,
    videoMeasured,
    networkGrade,
  );
  const budgetChanged =
    Number.isFinite(currentBudget) &&
    Number.isFinite(advertisedBudget) &&
    Math.abs(currentBudget - advertisedBudget) > 100000;
  if (
    (m.mode && pathMode !== m.mode) ||
    oldGrade !== networkGrade ||
    oldScrolling !== scrolling ||
    budgetChanged
  ) {
    if (m.mode && pathMode !== m.mode) {
      pathMode = m.mode;
      activity("实际传输路径 · " + (m.mode === "relay" ? "中继" : "直连"));
    }
    sendQuality();
  }
}
void refresh();
setInterval(() => {
  if ((!document.hidden && !target) || knownDevices.some(wakePending)) void refresh();
}, 20000);
