// 合并本页连接事件和已授权设备的运行摘要。仅保留可见列表，不写入浏览器存储。
const clock = new Intl.DateTimeFormat("zh-CN", {hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23"});
const day = new Intl.DateTimeFormat("zh-CN", {month: "numeric", day: "numeric"});

// 使用浏览器当地时间；跨日期的待机记录或登记期限同时显示日期。
export function localTime(date, now = new Date()) {
  return date.toDateString() === now.toDateString()
    ? clock.format(date) : day.format(date) + " " + clock.format(date);
}

// 两类事件共享 100 条上限。同毫秒完成的跨设备运行按固定顺序显示，避免轮询时反复换位。
function recent(rows) {
  return rows.sort((a, b) => a.at - b.at ||
    (a.deviceId || "").localeCompare(b.deviceId || "") ||
    (a.runId || "").localeCompare(b.runId || "")).slice(-100);
}

// 同一设备的完整快照替换旧结果。用运行编号区分相同文案，撤销或过期的记录随快照移除。
export function mergeResults(rows, deviceId, results) {
  const other = rows.filter(row => row.deviceId !== deviceId);
  const unique = new Map(results.map(result => [result.runId, result]));
  return recent(other.concat([...unique.values()].map(result => ({...result, deviceId}))));
}

// 构造文本节点。流程名、设备名和上报内容均不能作为 HTML 解析。
function label(tag, text, cls = "") {
  const el = document.createElement(tag);
  el.className = cls;
  el.textContent = text;
  return el;
}

// 普通事件和运行结果共用当地时钟。整条运行摘要支持触摸和键盘打开。
function makeRow(row, openRun) {
  const li = document.createElement("li");
  const date = new Date(row.at);
  const time = label("time", localTime(date));
  time.dateTime = date.toISOString();
  if (!row.runId) {
    li.append(time, label("span", row.message));
    return li;
  }
  li.className = "activity-result";
  const button = label("button", "", "activity-run");
  button.type = "button";
  button.setAttribute("aria-haspopup", "dialog");
  button.setAttribute("aria-controls", "automation-panel");
  const status = label("span", row.status, "automation-badge");
  status.dataset.state = row.state;
  const main = label("span", "", "activity-run-content");
  main.append(label("strong", row.title), status);
  if (row.message) main.append(label("span", row.message, "activity-run-text"));
  main.append(label("span", row.meta, "activity-run-meta"));
  button.append(time, main, label("span", "查看日志", "activity-run-link"));
  button.onclick = () => openRun(row.deviceId, row.runId, row.title);
  li.append(button);
  return li;
}

// 创建有界的 DOM 日志。查看早期记录时保持阅读位置，到底部后自动跟随。
export function createActivityLog(list, empty) {
  let rows = [];
  let previous = "";
  let following = true;
  let resumeAtBottom = false;
  list.addEventListener("scroll", () => {
    if (list.clientHeight) following = list.scrollHeight - list.clientHeight - list.scrollTop < 8;
  }, {passive: true});
  // 手机进入控制画面时主屏不可见；返回后再对齐在隐藏期间新增的记录。
  new ResizeObserver(() => {
    if (resumeAtBottom && list.clientHeight) {
      list.scrollTop = list.scrollHeight;
      resumeAtBottom = false;
    }
  }).observe(list);
  // 按时间插入离线补报，重用未变化的 DOM，避免轮询打断焦点或把阅读位置拉回底部。
  function render(next, openRun) {
    const old = new Map(rows.filter(r => r.runId).map(r => [r.deviceId + "/" + r.runId, r]));
    for (const row of next) {
      if (row.node) continue;
      const before = old.get(row.deviceId + "/" + row.runId);
      if (before && ["at","state","title","message","meta"].every(key => before[key] === row[key]))
        row.node = before.node;
      else row.node = makeRow(row, openRun);
    }
    if (rows.length === next.length && next.every((row, i) => row.node === rows[i].node)) return;
    if (list.clientHeight && !resumeAtBottom)
      following = list.scrollHeight - list.clientHeight - list.scrollTop < 8;
    const keep = new Set(next.map(row => row.node));
    const top = list.getBoundingClientRect().top;
    const anchor = !following && list.clientHeight &&
      rows.find(row => keep.has(row.node) && row.node.getBoundingClientRect().bottom > top)?.node;
    const offset = anchor && anchor.getBoundingClientRect().top;
    for (const row of rows) if (!keep.has(row.node)) row.node.remove();
    rows = next;
    empty.hidden = rows.length > 0;
    list.hidden = !rows.length;
    for (const [i, row] of rows.entries()) {
      if (list.children[i] !== row.node) list.insertBefore(row.node, list.children[i] || null);
    }
    if (anchor) list.scrollTop += anchor.getBoundingClientRect().top - offset;
    if (following && list.clientHeight) {
      list.scrollTop = list.scrollHeight;
      resumeAtBottom = false;
    } else if (following) resumeAtBottom = true;
  }
  // 连接事件继续抑制连续重复提示，运行结果由设备和运行编号独立去重。
  function write(message) {
    if (!message || message === previous) return;
    previous = message;
    render(recent([...rows, {at: Date.now(), message}]));
  }
  // 结果只从完整快照更新，精简的远控状态不能覆盖其它运行记录。
  function syncResults(id, results, openRun) {
    render(mergeResults(rows, id, results), openRun);
  }
  // 配对列表变化时同步清除无权查看的设备结果。
  function retainDevices(ids) {
    render(rows.filter(row => !row.deviceId || ids.has(row.deviceId)));
  }
  return {write, syncResults, retainDevices};
}
