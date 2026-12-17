// 文件收发与校验使用独立可靠通道，分块发送服从输入优先和缓冲背压。
const KiB = 1024;
const memoryLimit = 64 * 1024 * KiB;
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const validDigest = (h) => typeof h === "string" && /^[a-f\d]{64}$/i.test(h);
export function validName(name) {
  return (
    typeof name === "string" &&
    name.length > 0 &&
    name.length <= 255 &&
    name !== "." &&
    name !== ".." &&
    !/[\\/\x00-\x1f\x7f]/.test(name)
  );
}

// Streaming SHA-256 keeps uploads and OPFS-backed downloads bounded on mobile.
const round = Uint32Array.from([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
  0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
  0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
  0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
  0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
  0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
  0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
  0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
  0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);
const rotr = (v, n) => (v >>> n) | (v << (32 - n));
export class Sha256 {
  constructor() {
    this.state = Uint32Array.from([
      0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c,
      0x1f83d9ab, 0x5be0cd19,
    ]);
    this.buffer = new Uint8Array(64);
    this.length = 0;
    this.words = new Uint32Array(64);
  }
  block(bytes) {
    const w = this.words,
      dv = new DataView(bytes.buffer, bytes.byteOffset, 64);
    for (let i = 0; i < 16; i++) w[i] = dv.getUint32(i * 4);
    for (let i = 16; i < 64; i++) {
      const a = w[i - 15],
        b = w[i - 2];
      w[i] =
        w[i - 16] +
        (rotr(a, 7) ^ rotr(a, 18) ^ (a >>> 3)) +
        w[i - 7] +
        (rotr(b, 17) ^ rotr(b, 19) ^ (b >>> 10));
    }
    let [a, b, c, d, e, f, g, h] = this.state;
    for (let i = 0; i < 64; i++) {
      const t1 =
        h +
        (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) +
        ((e & f) ^ (~e & g)) +
        round[i] +
        w[i];
      const t2 =
        (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) +
        ((a & b) ^ (a & c) ^ (b & c));
      h = g;
      g = f;
      f = e;
      e = (d + t1) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (t1 + t2) >>> 0;
    }
    [a, b, c, d, e, f, g, h].forEach((v, i) => {
      this.state[i] += v;
    });
  }
  update(bytes) {
    let offset = 0,
      buffered = this.length % 64;
    this.length += bytes.length;
    if (buffered) {
      const n = Math.min(64 - buffered, bytes.length);
      this.buffer.set(bytes.subarray(0, n), buffered);
      offset = n;
      if (buffered + n === 64) this.block(this.buffer);
      else return;
    }
    while (offset + 64 <= bytes.length) {
      this.block(bytes.subarray(offset, offset + 64));
      offset += 64;
    }
    this.buffer.set(bytes.subarray(offset), 0);
  }
  hex() {
    const end = this.length % 64,
      padded = new Uint8Array(end < 56 ? 64 : 128);
    padded.set(this.buffer.subarray(0, end));
    padded[end] = 128;
    const dv = new DataView(padded.buffer);
    dv.setUint32(padded.length - 8, Math.floor(this.length / 0x20000000));
    dv.setUint32(padded.length - 4, this.length * 8);
    for (let i = 0; i < padded.length; i += 64)
      this.block(padded.subarray(i, i + 64));
    return [...this.state].map((v) => v.toString(16).padStart(8, "0")).join("");
  }
}

export class FileTransfer {
  constructor(channel, ui) {
    this.ch = channel;
    channel.bufferedAmountLowThreshold = 32 * KiB;
    this.ui = ui;
    this.queue = Promise.resolve();
    this.queuedBytes = 0;
    channel.onmessage = ({ data }) => {
      const size =
        typeof data === "string" ? data.length : (data.byteLength ?? data.size);
      if (this.queuedBytes + size > 4 * 1024 * KiB) {
        this.abort("文件接收队列已满");
        return;
      }
      this.queuedBytes += size;
      this.queue = this.queue
        .then(() => this.receive(data))
        .catch((e) => this.abort(e.message))
        .finally(() => {
          this.queuedBytes -= size;
        });
    };
    channel.onclose = () => this.dispose();
  }
  json(obj) {
    if (this.ch.readyState !== "open") throw Error("文件通道未就绪");
    this.ch.send(JSON.stringify(obj));
  }
  begin(mode, name) {
    if (this.disposed) throw Error("文件通道已关闭");
    if (this.task) throw Error("请先完成或取消当前传输");
    if (!validName(name)) throw Error("文件名无效");
    if (this.ch.readyState !== "open") throw Error("文件通道未就绪");
    this.ui.busy(true);
    this.task = { mode, name, hash: new Sha256(), count: 0, lastPaint: 0 };
    this.progress(this.task, true);
    return this.task;
  }
  upload(file) {
    const t = this.begin("put", file.name);
    t.file = file;
    t.size = file.size;
    this.json({ type: "put", name: t.name, size: t.size });
  }
  get(name) {
    this.begin("get", name);
    this.json({ type: "get", name });
  }
  list() {
    if (this.task) throw Error("当前正在传输文件");
    this.json({ type: "list" });
  }
  progress(t, force = false) {
    const now = Date.now();
    if (!force && now - t.lastPaint < 250) return;
    t.lastPaint = now;
    const done = Math.floor(t.count / KiB),
      total = t.size == null ? "?" : Math.ceil(t.size / KiB);
    this.ui.status(t.name + " · " + done + " / " + total + " KiB");
  }
  // 队列排空时立即唤醒，超时兜底以处理关闭、取消或未收到事件。
  async waitForDrain() {
    await new Promise((resolve) => {
      const done = () => {
        clearTimeout(timer);
        this.ch.removeEventListener("bufferedamountlow", done);
        resolve();
      };
      const timer = setTimeout(done, 60);
      this.ch.addEventListener("bufferedamountlow", done);
    });
  }
  // 对所有路径按相同的 16 KiB 协议分块，遇到拥塞或操作时给控制和视频让行。
  async sendChunks(t) {
    while (t.count < t.size && this.task === t) {
      if (this.ui.paused() || this.ui.inputBusy()) {
        await wait(60);
        continue;
      }
      if (this.ch.bufferedAmount > 64 * KiB) {
        await this.waitForDrain();
        continue;
      }
      const bytes = new Uint8Array(
        await t.file.slice(t.count, t.count + 16 * KiB).arrayBuffer(),
      );
      if (this.task !== t) return;
      if (this.ui.paused() || this.ui.inputBusy()) continue;
      this.ch.send(bytes);
      t.hash.update(bytes);
      t.count += bytes.length;
      this.progress(t);
    }
    if (this.task !== t) return;
    t.digest = t.hash.hex();
    this.json({ type: "finish", sha256: t.digest });
    this.progress(t, true);
  }
  async releaseSaved() {
    const s = this.saved;
    this.saved = null;
    this.ui.save(null);
    if (!s) return;
    URL.revokeObjectURL(s.url);
    if (s.dir) await s.dir.removeEntry(s.temp).catch(() => {});
  }
  async openOutput(t) {
    try {
      const root = await navigator.storage.getDirectory();
      t.dir = await root.getDirectoryHandle("remote-control-downloads", {
        create: true,
      });
      t.temp = crypto.randomUUID();
      t.handle = await t.dir.getFileHandle(t.temp, { create: true });
      t.writer = await t.handle.createWritable();
      if (this.task !== t) {
        await this.cleanup(t);
        return;
      }
    } catch {
      await this.cleanup(t);
      t.dir = null;
      t.writer = null;
      t.handle = null;
      if (t.size > memoryLimit)
        throw Error("此浏览器没有可用的临时文件空间，内存接收上限为 64 MiB");
      t.parts = [];
    }
  }
  async cleanup(t) {
    if (t?.writer) await t.writer.abort().catch(() => {});
    if (t?.dir && t.temp) await t.dir.removeEntry(t.temp).catch(() => {});
  }
  abort(message = "传输已取消", notify = true) {
    if (this.task && notify && this.ch.readyState === "open")
      this.json({ type: "cancel" });
    const t = this.task;
    this.task = null;
    void this.cleanup(t);
    this.ui.busy(false);
    this.ui.status(message);
  }
  dispose() {
    if (this.disposed) return;
    this.disposed = true;
    this.ch.onclose = null;
    this.ch.onmessage = null;
    this.abort("", false);
    void this.releaseSaved();
  }
  async receive(data) {
    if (this.disposed) return;
    const t = this.task;
    if (typeof data !== "string") {
      if (t?.mode !== "get" || !t.started) return;
      const bytes = new Uint8Array(
        data instanceof Blob ? await data.arrayBuffer() : data,
      );
      if (
        !bytes.length ||
        bytes.length > 16 * KiB ||
        t.count + bytes.length > t.size
      )
        throw Error("文件分块或长度不符");
      if (t.writer) await t.writer.write(bytes);
      else t.parts.push(bytes);
      if (this.task !== t) return;
      t.hash.update(bytes);
      t.count += bytes.length;
      this.progress(t);
      return;
    }
    const m = JSON.parse(data);
    if (m.type === "listing") {
      this.ui.list(Array.isArray(m.items) ? m.items : []);
      return;
    }
    if (m.type === "error") {
      this.abort(m.message || "设备文件操作失败", false);
      return;
    }
    if (!t) return;
    if (m.type === "cancel") {
      this.abort("设备已取消传输", false);
      return;
    }
    if (m.type === "ready" && t.mode === "put" && !t.started) {
      t.started = true;
      void this.sendChunks(t).catch((e) => {
        if (this.task === t) this.abort(e.message);
      });
      return;
    }
    if (m.type === "done" && t.mode === "put") {
      if (!t.digest || m.sha256 !== t.digest) throw Error("上传校验失败");
      this.task = null;
      this.ui.busy(false);
      this.ui.status("上传完成，SHA-256 已核对");
      this.list();
      return;
    }
    if (m.type === "begin" && t.mode === "get" && !t.started) {
      if (m.name !== t.name || !Number.isSafeInteger(m.size) || m.size < 0)
        throw Error("下载元数据不符");
      t.size = m.size;
      t.started = true;
      await this.openOutput(t);
      return;
    }
    if (m.type === "finish" && t.mode === "get" && t.started) {
      if (
        t.count !== t.size ||
        !validDigest(m.sha256) ||
        t.hash.hex() !== m.sha256.toLowerCase()
      )
        throw Error("下载校验失败");
      if (t.writer) {
        await t.writer.close();
        t.writer = null;
      }
      const blob = t.handle ? await t.handle.getFile() : new Blob(t.parts);
      await this.releaseSaved();
      if (this.task !== t) return;
      const url = URL.createObjectURL(blob);
      this.saved = { url, dir: t.dir, temp: t.temp };
      t.dir = null;
      this.json({ type: "done", sha256: m.sha256 });
      this.task = null;
      this.ui.busy(false);
      this.ui.save(url, t.name);
      this.ui.status("下载完成，SHA-256 已核对");
      return;
    }
  }
}
