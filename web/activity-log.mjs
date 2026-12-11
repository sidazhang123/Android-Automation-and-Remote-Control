// 控制台只在当前页面保留连接事件，轮询和媒体统计不产生周期性日志。
const clock = new Intl.DateTimeFormat("zh-CN", {hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23"});
const day = new Intl.DateTimeFormat("zh-CN", {month: "numeric", day: "numeric"});

// 使用浏览器当地时间；跨日期的待机记录或登记期限同时显示日期。
export function localTime(date, now = new Date()) {
  return date.toDateString() === now.toDateString()
    ? clock.format(date) : day.format(date) + " " + clock.format(date);
}

// 创建有界的 DOM 日志。查看早期记录时保持阅读位置，到底部后自动跟随。
export function createActivityLog(list, empty) {
  const limit = 100;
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
  return (message) => {
    if (!message || message === previous) return;
    previous = message;
    if (list.clientHeight && !resumeAtBottom)
      following = list.scrollHeight - list.clientHeight - list.scrollTop < 8;
    const now = new Date();
    const item = document.createElement("li");
    const time = document.createElement("time");
    time.dateTime = now.toISOString();
    time.textContent = localTime(now);
    const text = document.createElement("span");
    text.textContent = message;
    item.append(time, text);
    empty.hidden = true;
    list.hidden = false;
    list.append(item);
    if (list.childElementCount > limit) {
      const oldTop = list.scrollTop;
      const first = list.firstElementChild;
      const height = first.offsetHeight;
      first.remove();
      if (!following && list.clientHeight) list.scrollTop = Math.max(0, oldTop - height);
    }
    if (following && list.clientHeight) {
      list.scrollTop = list.scrollHeight;
      resumeAtBottom = false;
    } else if (following) resumeAtBottom = true;
  };
}
