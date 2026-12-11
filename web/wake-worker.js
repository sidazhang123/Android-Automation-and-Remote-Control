// 浏览器交付已登记的上线推送时显示通知。无需页面运行或在后台读取授权与设备列表。
self.addEventListener("push", event => {
  event.waitUntil(self.registration.showNotification("登记唤醒的设备已上线", {
    body: "点此刷新设备列表，显示「可连接」时即可选择设备。",
    tag: "remote-wake-ready",
  }));
});

// 点击通知仅返回控制台，设备身份与最新状态由原页面重新检查。
self.addEventListener("notificationclick", event => {
  event.notification.close();
  event.waitUntil(focusConsole());
});

// 优先返回本作用域内打开的控制台；页面已关闭则重开入口，沿用当前配对权限。
async function focusConsole() {
  const entrance = new URL(self.registration.scope);
  const windows = await self.clients.matchAll({type: "window", includeUncontrolled: true});
  const existing = windows.find(client => {
    const page = new URL(client.url);
    return page.origin === entrance.origin && page.pathname === entrance.pathname && !page.search;
  });
  if (existing) {
    existing.postMessage({type: "refresh-wake-devices"});
    await existing.focus();
  }
  else await self.clients.openWindow(entrance.href);
}
