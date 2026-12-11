// 控制端的 Web Push 订阅仅由用户开启。服务器保存当前浏览器的订阅，服务工作线程负责闭页提醒。

// 将服务端 VAPID 公钥转换为 PushManager 接受的 P-256 未压缩公钥。
export function applicationKey(encoded) {
  if (typeof encoded !== "string" || !/^[A-Za-z0-9_-]{87}$/.test(encoded)) {
    throw Error("服务端上线通知暂不可用。");
  }
  const raw = atob(encoded.replace(/-/g, "+").replace(/_/g, "/") + "=");
  const key = Uint8Array.from(raw, c => c.charCodeAt(0));
  if (key.length !== 65 || key[0] !== 4) throw Error("服务端上线通知密钥无效。");
  return key;
}

// 仅复用使用当前服务器公钥创建的订阅，服务器密钥变更时需重新登记。
function sameKey(subscription, key) {
  const saved = new Uint8Array(subscription.options.applicationServerKey);
  return saved.length === key.length && key.every((byte, index) => saved[index] === byte);
}

// 等待当前入口注册的工作线程生效，避免使用同域其他入口的推送订阅。
async function activeRegistration(base) {
  const workerUrl = new URL("wake-worker.js", base);
  const registration = await navigator.serviceWorker.register(workerUrl, {scope: base.pathname});
  const worker = registration.installing || registration.waiting || registration.active;
  if (!worker) throw Error("无法启动上线通知服务。");
  if (registration.active?.state === "activated") return registration;
  await new Promise((resolve, reject) => {
    const changed = () => {
      if (worker.state === "activated") resolve();
      else if (worker.state === "redundant") reject(Error("浏览器未能启用上线通知。"));
      else return;
      worker.removeEventListener("statechange", changed);
    };
    worker.addEventListener("statechange", changed);
    changed();
  });
  return registration;
}

// 区分 iPhone/iPad 的普通浏览器与主屏幕 App。桌面模式的 iPad 使用 Mac 平台标识。
export function iosHomeScreenHint(client, standalone) {
  const ios = /iPhone|iPad|iPod/.test(client.userAgent) ||
    (client.platform === "MacIntel" && client.maxTouchPoints > 1);
  return ios && !standalone;
}

// 仅在配对后准备公钥与工作线程。用户实际点击时可直接调用 subscribe，保留 WebKit 所需的手势。
export function setupWakeNotifications(button, installHint, base, request, status, refresh) {
  const standalone = navigator.standalone === true || matchMedia("(display-mode: standalone)").matches;
  if (iosHomeScreenHint(navigator, standalone)) {
    installHint.textContent = "iOS 16.4 及以上可接收上线通知。在分享菜单选择「添加到主屏幕」，从主屏幕图标打开控制台，再点「开启上线通知」。";
    installHint.hidden = false;
    return () => {};
  }
  if (!window.isSecureContext || !("PushManager" in window) || !("Notification" in window) ||
      !("serviceWorker" in navigator)) {
    if (standalone) {
      installHint.textContent = "当前环境不支持系统推送，可返回设备列表查看上线状态。";
      installHint.hidden = false;
    }
    return () => {};
  }
  let subscription = null;
  let registration = null;
  let key = null;
  let busy = false;
  let paired = false;
  let generation = 0;

  // 更新订阅按钮；准备失败允许立即重试，无需刷新页面。
  function draw() {
    button.hidden = !paired;
    button.disabled = busy;
    button.dataset.subscribed = String(Boolean(subscription));
    if (subscription) button.textContent = "关闭上线通知";
    else if (registration) button.textContent = "开启上线通知";
    else button.textContent = busy ? "正在准备上线通知…" : "重新准备上线通知";
  }

  // 用户完成配对时预取公钥并注册本入口工作线程。已存在的订阅按当前授权同步到服务端。
  async function prepare() {
    const current = generation;
    busy = true;
    draw();
    try {
      const config = await request("api/wake-push-key");
      const nextKey = applicationKey(config.publicKey);
      if (current !== generation) return;
      const nextRegistration = await activeRegistration(base);
      if (current !== generation) return;
      let existing = await nextRegistration.pushManager.getSubscription();
      if (existing && !sameKey(existing, nextKey)) {
        if (!await existing.unsubscribe()) throw Error("旧通知订阅暂时无法更新，请重试。");
        existing = null;
      }
      if (current !== generation) return;
      if (existing) await request("api/wake-push", {subscription: existing.toJSON()});
      if (current === generation) {
        key = nextKey;
        registration = nextRegistration;
        subscription = existing;
      }
    } catch {
      if (current === generation) status("未能准备上线通知，可重试或返回查看设备列表。");
    } finally {
      if (current === generation) {
        busy = false;
        draw();
      }
    }
  }

  navigator.serviceWorker.addEventListener("message", event => {
    if (event.origin === location.origin && event.data?.type === "refresh-wake-devices" &&
        event.source?.scriptURL === new URL("wake-worker.js", base).href) void refresh();
  });
  button.onclick = async () => {
    if (busy || !paired) return;
    if (!registration) return prepare();
    const current = generation;
    busy = true;
    draw();
    try {
      if (subscription) {
        const endpoint = subscription.endpoint;
        if (!await subscription.unsubscribe()) throw Error("浏览器未能关闭该通知订阅，请重试。");
        subscription = null;
        await request("api/wake-push", {remove: true, endpoint});
        status("本设备的上线通知已关闭。");
        return;
      }
      // subscribe 是本次手势里的第一个异步调用。浏览器在这里展示原生授权请求。
      const next = await registration.pushManager.subscribe({userVisibleOnly: true, applicationServerKey: key});
      try {
        if (current !== generation) { await next.unsubscribe(); return; }
        await request("api/wake-push", {subscription: next.toJSON()});
      } catch (error) {
        await next.unsubscribe().catch(() => {});
        throw error;
      }
      if (current === generation) {
        subscription = next;
        status("上线通知已开启。登记唤醒的设备上线后，点通知可返回查看。");
      }
    } catch (error) {
      if (current === generation) {
        const message = error instanceof DOMException ? "请检查系统通知权限与推送网络。" : error.message;
        status(message + " 可返回本页查看设备状态。");
      }
    } finally {
      if (current === generation) {
        busy = false;
        draw();
      }
    }
  };

  // 设备列表刷新可多次调用，仅配对状态变化时重建准备，撤销授权立即清理页面状态。
  return async hasDevices => {
    if (hasDevices === paired) return;
    generation++;
    paired = hasDevices;
    key = registration = subscription = null;
    busy = false;
    if (hasDevices) await prepare();
    else draw();
  };
}
