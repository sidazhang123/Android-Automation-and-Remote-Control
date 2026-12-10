import {
  PeerSession,
  effectiveQuality,
  fileBudget,
  GestureMotion,
  readMetrics,
  videoPoint,
} from "./rtc.mjs";
import { FileTransfer, validName } from "./files.mjs";
import { parsePairCode, pairedTarget } from "./pairing.mjs";

const $ = (id) => document.getElementById(id);
const put = (id, value) => {
  $(id).textContent = value;
};
const status = (message) => put("session-state", message);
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
  userQuality = null,
  desired = null;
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
const pointers = new Map(),
  pendingMoves = new Map();
let moveFrame = 0;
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
  const r = await fetch(path, {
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
      device_offline: "设备当前离线",
      device_busy: "设备正被另一个会话控制",
      device_not_ready: "设备尚未准备好画面",
      wake_failed: "手机唤醒失败，请在手机上检查服务状态",
      local_unlock_required: "手机需要在本机解锁后继续",
      wake_timeout: "等待手机唤醒超时，请稍后重试",
      relay_denied: "当前会话不允许中继",
      relay_unavailable: "直连未建立，服务器未配置可用中继",
      relay_busy: "中继并发额度已满",
      rate_limit: "请求过于频繁，请稍后再试",
      peer_ended: "对端已结束会话",
      peer_disconnected: "设备连接已中断",
      device_reconnected: "手机已重新上线",
    }[value] || value
  );
}
let initiallyFocusedPair = false;
function layoutForDevices(hasDevices) {
  document.querySelector(".workspace").hidden = !hasDevices;
  document
    .querySelector(".console")
    .classList.toggle("pair-first", !hasDevices);
  if (
    !hasDevices &&
    !initiallyFocusedPair &&
    document.activeElement === document.body
  ) {
    initiallyFocusedPair = true;
    $("pair-code").focus({ preventScroll: true });
  }
}
function renderDevices(items) {
  knownDevices = items;
  layoutForDevices(items.length > 0 || Boolean(target));
  const list = $("devices");
  list.replaceChildren();
  if (!items.length) {
    const msg = document.createElement("p");
    msg.textContent = "暂无已配对设备";
    list.append(msg);
  }
  for (const d of items) {
    if (typeof d.id !== "string") continue;
    const b = makeButton("", () => chooseDevice(d));
    b.dataset.deviceId = d.id;
    b.disabled = !d.online;
    const name = document.createElement("span");
    name.className = "device-name";
    name.textContent = d.name || d.id;
    const state = document.createElement("small");
    state.textContent = d.online ? "在线" : "离线";
    b.append(name, state);
    list.append(b);
  }
}
function setListError(showError) {
  document
    .querySelector(".console")
    .classList.toggle("list-unavailable", showError);
  $("refresh").textContent = showError ? "重试" : "刷新";
}
async function refresh() {
  const current = ++fetchVersion;
  try {
    const { devices } = await request("/api/devices");
    const items = Array.isArray(devices) ? devices : [];
    if (current === fetchVersion) {
      setListError(false);
      if (target && !items.some((d) => d.id === target.id)) {
        finish("此设备的授权已失效");
        put("account-status", "此设备的授权已失效，请在手机上重新配对");
      }
      renderDevices(items);
    }
    return items;
  } catch (e) {
    if (current !== fetchVersion) return null;
    const unauthorized = e.status === 401 || e.status === 403;
    setListError(!unauthorized);
    if (unauthorized) {
      if (target || ws || knownDevices.length) {
        finish("浏览器授权已失效");
        put("account-status", "浏览器授权已失效，请在手机上重新配对");
      }
      renderDevices([]);
      return null;
    }
    renderDevices(knownDevices);
    const p = document.createElement("p");
    p.textContent = e.message;
    p.className = "fetch-error";
    $("devices").prepend(p);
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
  if (pairing) return;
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
    const response = await request("/api/pair", { code: parsed.code });
    pairInput.value = "";
    const device = pairedTarget(response, await refresh(), previousIds);
    if (!device) put("account-status", "配对成功，请在列表中选择设备");
    else if (!device.online)
      put("account-status", "配对成功，设备当前离线。上线后可从列表连接。");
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
  $("direct-only").checked = localStorage.getItem("remote.directOnly") === "1";
} catch {}
$("direct-only").onchange = () => {
  try {
    localStorage.setItem(
      "remote.directOnly",
      $("direct-only").checked ? "1" : "0",
    );
  } catch {}
};
function send(message) {
  if (ws?.readyState !== WebSocket.OPEN) throw Error("协调服务连接已断开");
  ws.send(JSON.stringify(message));
}
function chooseDevice(d) {
  layoutForDevices(true);
  if (target?.id === d.id) return;
  if (target) finish("会话已切换");
  target = d;
  desired = d;
  document.body.classList.add("active");
  retry = 0;
  $("direct-only").disabled = true;
  $("disconnect").disabled = false;
  put("active-device", d.name || d.id);
  notice("");
  openSocket();
}
function openSocket() {
  clearTimeout(retryTimer);
  if (!desired) return;
  if (!window.isSecureContext || !window.RTCPeerConnection) {
    finish("需要使用受信任的 HTTPS 页面或本机 localhost");
    return;
  }
  status("正在联系协调服务");
  const sock = new WebSocket(
    new URL("/ws", location.href.replace(/^http/, "ws")),
  );
  ws = sock;
  let chain = Promise.resolve();
  sessionTimer = setTimeout(() => {
    if (ws === sock) sock.close();
  }, 15000);
  sock.onopen = () => {
    if (ws !== sock || !target) return;
    lastPong = Date.now();
    clearTimeout(sessionTimer);
    send({
      type: "connect",
      deviceId: target.id,
      directOnly: $("direct-only").checked,
    });
    status("等待设备响应");
    setSessionTimeout(50000, "设备未响应");
    clearInterval(heartbeat);
    heartbeat = setInterval(() => {
      if (ws !== sock || sock.readyState !== WebSocket.OPEN) return;
      if (Date.now() - lastPong > 70000) {
        sock.close();
        return;
      }
      send({ type: "ping" });
    }, 20000);
  };
  sock.onmessage = (e) => {
    chain = chain
      .then(async () => {
        if (ws !== sock) return;
        const m = JSON.parse(e.data);
        await handleSignal(m);
      })
      .catch((e) => {
        if (ws === sock) finish("会话失败 · " + e.message);
      });
  };
  sock.onclose = () => {
    if (ws === sock) reconnect("协调连接已中断");
  };
  sock.onerror = () => {
    if (ws === sock) status("协调服务暂不可达");
  };
}
function setSessionTimeout(ms, reason) {
  clearTimeout(sessionTimer);
  sessionTimer = setTimeout(() => finish(reason), ms);
}
function closeLocal() {
  clearTimeout(sessionTimer);
  clearInterval(heartbeat);
  clearInterval(metricTimer);
  if (moveFrame) cancelAnimationFrame(moveFrame);
  moveFrame = 0;
  releasePointers();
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
  userQuality = null;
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
    old.close();
  }
}
function endPeer(reason) {
  if (peer && ws?.readyState === WebSocket.OPEN) {
    try {
      send({ type: "end", sessionId: peer.id, reason });
    } catch {}
  }
}
function finish(reason) {
  clearTimeout(retryTimer);
  desired = null;
  target = null;
  endPeer("browser ended");
  closeLocal();
  document.body.classList.remove("active");
  $("direct-only").disabled = false;
  $("disconnect").disabled = true;
  status(reason);
  put("active-device", "控制会话");
}
function reconnect(reason) {
  if (!desired) return;
  endPeer("reconnect");
  closeLocal();
  retry++;
  if (retry > 5) {
    finish("自动重连已超时，可重新选择设备");
    return;
  }
  const delay = Math.min(12000, 1000 * 2 ** (retry - 1));
  status(reason + "，" + Math.round(delay / 1000) + " 秒后重试");
  clearTimeout(retryTimer);
  retryTimer = setTimeout(openSocket, delay);
}
$("disconnect").onclick = () => finish("已主动断开");
function networkChanged() {
  if (!desired) return;
  $("scope").value = "";
  if (peer && ws?.readyState === WebSocket.OPEN) {
    void peer.retryDirect().catch(() => reconnect("网络已切换"));
    return;
  }
  if (!peer && ws?.readyState !== WebSocket.OPEN) {
    closeLocal();
    openSocket();
  }
}
window.addEventListener("online", networkChanged);
let connectionType = navigator.connection?.type;
navigator.connection?.addEventListener("change", () => {
  const next = navigator.connection.type;
  if (next && next !== connectionType) {
    connectionType = next;
    networkChanged();
  }
});
window.addEventListener("pagehide", () => {
  if (target) finish("已离开控制页");
});

async function handleSignal(m) {
  if (m.type === "pong") {
    lastPong = Date.now();
    return;
  }
  if (m.type === "error") {
    if (m.code === "device_offline" && retry > 0) {
      reconnect("等待手机重新上线");
      return;
    }
    const reason = explain(m.code || m.message || "连接被拒绝");
    finish(reason);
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
    let p;
    p = new PeerSession(m, send, {
      track: (stream) => {
        if (peer !== p) return;
        video.srcObject = stream;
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
        if (peer !== p) return;
        controlsReady = true;
        $("controls").disabled = false;
        retry = 0;
        if (video.videoWidth) clearTimeout(sessionTimer);
        sendQuality();
        status("控制通道已连接");
      },
      controlClose: () => {
        if (peer === p) reconnect("控制通道已关闭");
      },
      status: (msg) => {
        if (peer === p) status(msg);
      },
      fail: (msg) => {
        if (peer === p) finish(msg);
      },
      recover: () => {
        if (peer === p) reconnect("正在恢复网络");
      },
      message: (m) => {
        if (peer === p) deviceMessage(m);
      },
    });
    peer = p;
    transfer = new FileTransfer(p.file, {
      relay: () => pathMode !== "direct",
      budget: () =>
        fileBudget(pathMode, videoTarget, videoMeasured, networkGrade),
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
    status("等待手机准备画面");
    return;
  }
  if (!peer || m.sessionId !== peer.id) return;
  switch (m.type) {
    case "ready":
      setSessionTimeout(45000, "未收到可用的首帧和控制通道");
      status("正在尝试直连");
      await peer.start();
      clearInterval(metricTimer);
      metricTimer = setInterval(
        () => void updateMetrics().catch(() => {}),
        1000,
      );
      break;
    case "answer":
      await peer.answer(m.sdp);
      break;
    case "candidate":
      await peer.addCandidate(m.candidate);
      break;
    case "relay":
      await peer.allowRelay(m.iceServers);
      break;
    case "end":
      if (m.reason === "peer_disconnected" || m.reason === "device_reconnected")
        reconnect(explain(m.reason));
      else {
        finish(explain(m.reason || "设备已结束会话"));
        if (m.reason === "revoked" || m.reason === "authorization_expired")
          put("account-status", explain(m.reason) + "，请在手机上重新配对");
      }
      void refresh();
      break;
  }
}
function command(obj) {
  if (!peer || !controlsReady) throw Error("当前没有活动控制会话");
  lastInput = Date.now();
  peer.command(obj);
}
function action(obj) {
  command({ ...obj, id: crypto.randomUUID() });
}
function deviceMessage(m) {
  if (m.type === "display") {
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
$("text").oncompositionstart = () => {
  composing = true;
};
$("text").oncompositionend = () => {
  composing = false;
};
$("text").onkeydown = (e) => {
  if (e.key === "Enter" && (e.isComposing || e.keyCode === 229 || composing))
    e.preventDefault();
};
$("text-form").onsubmit = (e) => {
  e.preventDefault();
  if (composing || !$("text").value) return;
  try {
    action({ type: "text", text: $("text").value });
    $("text").value = "";
  } catch (err) {
    notice(err.message);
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
video.onloadeddata = () => {
  updateVideoRatio();
  $("screen-empty").hidden = video.videoWidth > 0;
  if (video.videoWidth && controlsReady) clearTimeout(sessionTimer);
};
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
  if (document.hidden) releasePointers();
  else void refresh();
});
function sendQuality() {
  if (!controlsReady) return;
  const mode = pathMode || (peer.relaySupplied ? "relay" : "direct");
  const effective = effectiveQuality(
    mode,
    userQuality,
    networkGrade,
    scrolling,
  );
  videoTarget = effective.bitrate;
  const budget = fileBudget(mode, videoTarget, videoMeasured, networkGrade);
  advertisedBudget = budget;
  $("edge").value = effective.longEdge;
  $("quality-fps").value = effective.fps;
  $("quality-rate").value = effective.bitrate / 1000;
  const message = { type: "quality", ...effective, path: mode };
  if (Number.isFinite(budget)) message.fileMaxBps = budget;
  peer.command(message);
}
$("quality-form").onsubmit = (e) => {
  e.preventDefault();
  userQuality = {
    longEdge: Number($("edge").value),
    fps: Number($("quality-fps").value),
    bitrate: Number($("quality-rate").value) * 1000,
  };
  try {
    sendQuality();
    notice(pathMode === "relay" ? "已应用中继限额内的画质" : "已发送画质设置");
  } catch (err) {
    notice(err.message);
  }
};
async function updateMetrics() {
  const p = peer;
  if (!p) return;
  const stats = await p.pc.getStats();
  if (peer !== p) return;
  const m = readMetrics(stats, previousVideo, $("scope").value);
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
  const currentBudget = fileBudget(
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
    if (m.mode) pathMode = m.mode;
    sendQuality();
  }
}
void refresh();
setInterval(() => {
  if (!document.hidden && !target) void refresh();
}, 20000);
