export const profiles = Object.freeze({
  direct: { longEdge: 800, fps: 15, bitrate: 700000 },
  relay: { longEdge: 800, fps: 12, bitrate: 600000 },
  scrolling: { longEdge: 800, fps: 15, bitrate: 1000000 },
  weak: { longEdge: 640, fps: 8, bitrate: 300000 },
  weaker: { longEdge: 640, fps: 6, bitrate: 220000 },
  poor: { longEdge: 640, fps: 4, bitrate: 150000 },
});

export function videoPoint(rect, width, height, x, y, clamp = false) {
  if (!width || !height || !rect.width || !rect.height) return null;
  const scale = Math.min(rect.width / width, rect.height / height);
  const w = width * scale,
    h = height * scale;
  const nx = (x - rect.left - (rect.width - w) / 2) / w;
  const ny = (y - rect.top - (rect.height - h) / 2) / h;
  if (!clamp && (nx < 0 || nx > 1 || ny < 0 || ny > 1)) return null;
  return { x: Math.max(0, Math.min(1, nx)), y: Math.max(0, Math.min(1, ny)) };
}

export function readMetrics(stats, last, confirmedScope = "") {
  const records = [...stats.values()];
  const video = records.find(
    (s) => s.type === "inbound-rtp" && (s.kind || s.mediaType) === "video",
  );
  const transport =
    stats.get(video?.transportId) ||
    records.find((s) => s.type === "transport" && s.selectedCandidatePairId);
  const pair =
    stats.get(transport?.selectedCandidatePairId) ||
    records.find((s) => s.type === "candidate-pair" && s.selected === true);
  const local = stats.get(pair?.localCandidateId),
    remote = stats.get(pair?.remoteCandidateId);
  const relayed =
    local?.candidateType === "relay" || remote?.candidateType === "relay";
  const known = Boolean(local?.candidateType && remote?.candidateType);
  let path = "正在核实路径";
  if (relayed) path = "服务器中继";
  else if (known) {
    if (confirmedScope === "lan") path = "局域网直连（已确认）";
    else if (confirmedScope === "wan") path = "公网直连（已确认）";
    else if (
      local.candidateType === "host" &&
      remote.candidateType === "host" &&
      [/^169\.254\./, /^fe[89ab][0-9a-f]:/i].some(
        (pattern) =>
          pattern.test(local.address || "") &&
          pattern.test(remote.address || ""),
      )
    )
      path = "局域网直连（链路本地地址）";
    else path = "直连 · 网络范围待确认";
  }
  const elapsed =
    video && last && video.id === last.id
      ? (video.timestamp - last.timestamp) / 1000
      : 0;
  const bps =
    elapsed > 0
      ? ((video.bytesReceived - last.bytesReceived) * 8) / elapsed
      : null;
  const fps =
    video?.framesPerSecond ??
    (elapsed > 0 ? (video.framesDecoded - last.framesDecoded) / elapsed : null);
  const received =
    elapsed > 0 ? video.packetsReceived - last.packetsReceived : 0;
  const lost = elapsed > 0 ? video.packetsLost - last.packetsLost : 0;
  const loss =
    received >= 0 && lost >= 0 && received + lost >= 5
      ? lost / (received + lost)
      : null;
  return {
    path,
    mode: relayed ? "relay" : known ? "direct" : null,
    bps,
    fps,
    rtt:
      pair?.currentRoundTripTime != null
        ? pair.currentRoundTripTime * 1000
        : null,
    loss,
    video,
  };
}

export function effectiveQuality(
  mode,
  chosen,
  network = "normal",
  scrolling = false,
) {
  const relay = mode === "relay";
  const preset =
    network === "poor"
      ? profiles.poor
      : network === "weaker"
        ? profiles.weaker
        : network === "weak"
          ? profiles.weak
          : scrolling
            ? profiles.scrolling
            : profiles[relay ? "relay" : "direct"];
  const requested = chosen || preset;
  const max =
    network === "poor"
      ? profiles.poor
      : network === "weaker"
        ? profiles.weaker
        : network === "weak"
          ? { longEdge: 640, fps: 8, bitrate: 350000 }
          : relay
            ? {
                longEdge: 800,
                fps: scrolling ? 15 : 12,
                bitrate: scrolling ? 1200000 : 800000,
              }
            : requested;
  return {
    longEdge: Math.min(requested.longEdge, max.longEdge),
    fps: Math.min(requested.fps, max.fps),
    bitrate: Math.min(requested.bitrate, max.bitrate),
  };
}
export function fileBudget(
  mode,
  targetVideoBps,
  measuredVideoBps,
  network = "normal",
) {
  if (network !== "normal") return 0;
  if (mode === "direct") return Infinity;
  // Keep headroom for control/short spikes; both sender and receiver use the same current allowance.
  return Math.max(
    0,
    Math.floor(
      3200000 - Math.max(targetVideoBps, measuredVideoBps || 0) - 120000,
    ),
  );
}
export class GestureMotion {
  constructor() {
    this.active = new Map();
    this.until = 0;
  }
  start(id, position, time) {
    this.active.set(id, { position, since: time, count: 0 });
  }
  move(id, position, time) {
    const g = this.active.get(id);
    if (!g) return;
    if (
      Math.hypot(position.x - g.position.x, position.y - g.position.y) < 0.004
    )
      return;
    g.position = position;
    g.count++;
    if (g.count >= 4 && time - g.since >= 400) this.until = time + 1600;
  }
  end(id) {
    this.active.delete(id);
  }
  clear() {
    this.active.clear();
    this.until = 0;
  }
}

export class PeerSession {
  constructor(session, send, callbacks) {
    this.id = session.sessionId;
    this.directOnly = session.directOnly;
    this.signal = (message) => send({ ...message, sessionId: this.id });
    this.events = callbacks;
    this.directServers = session.iceServers || [];
    this.pc = new RTCPeerConnection({ iceServers: this.directServers });
    this.pending = [];
    this.relayRequested = false;
    this.relaySupplied = false;
    this.selectedMode = null;
    this.renewing = false;
    this.renewAt = 0;
    this.closed = false;
    const video = this.pc.addTransceiver("video", { direction: "recvonly" });
    const capabilities = globalThis.RTCRtpReceiver?.getCapabilities?.("video");
    if (video?.setCodecPreferences && capabilities?.codecs) {
      const codecs = capabilities.codecs
        .slice()
        .sort(
          (a, b) =>
            Number(b.mimeType.toLowerCase() === "video/h264") -
            Number(a.mimeType.toLowerCase() === "video/h264"),
        );
      video.setCodecPreferences(codecs);
    }
    this.control = this.pc.createDataChannel("control", { ordered: true });
    this.file = this.pc.createDataChannel("file", { ordered: true });
    this.file.binaryType = "arraybuffer";
    this.pc.ontrack = (e) =>
      callbacks.track(e.streams[0] || new MediaStream([e.track]));
    this.pc.onicecandidate = (e) => {
      if (!e.candidate?.candidate || this.closed) return;
      const { candidate, sdpMid, sdpMLineIndex } = e.candidate;
      this.signal({
        type: "candidate",
        candidate: { candidate, sdpMid, sdpMLineIndex },
      });
    };
    this.pc.oniceconnectionstatechange = () => this.iceChanged();
    this.control.onopen = () => callbacks.controlOpen();
    this.control.onclose = () => {
      if (!this.closed) callbacks.controlClose();
    };
    this.control.onmessage = (e) => {
      try {
        callbacks.message(JSON.parse(e.data));
      } catch {
        callbacks.status("设备返回了无法读取的操作消息");
      }
    };
  }
  get connected() {
    return ["connected", "completed"].includes(this.pc.iceConnectionState);
  }
  async offer(restart = false) {
    if (this.closed || this.pc.signalingState !== "stable") return false;
    const offer = await this.pc.createOffer({ iceRestart: restart });
    if (this.closed) return false;
    await this.pc.setLocalDescription(offer);
    if (this.closed) return false;
    this.signal({ type: "offer", sdp: offer.sdp });
    return true;
  }
  async start() {
    if (this.started) return;
    this.started = true;
    if (await this.offer()) this.arm(8000);
  }
  async answer(sdp) {
    if (this.pc.signalingState !== "have-local-offer") return;
    await this.pc.setRemoteDescription({ type: "answer", sdp });
    for (const c of this.pending.splice(0)) await this.addCandidate(c);
    if (this.deferredRelay && !this.closed) {
      const servers = this.deferredRelay;
      this.deferredRelay = null;
      await this.allowRelay(servers);
    }
  }
  async addCandidate(c) {
    if (!c?.candidate || this.closed) return;
    if (!this.pc.remoteDescription) {
      if (this.pending.length < 256) this.pending.push(c);
      return;
    }
    try {
      await this.pc.addIceCandidate(c);
    } catch (err) {
      if (err.name !== "OperationError") throw err;
    }
  }
  arm(ms) {
    clearTimeout(this.timer);
    this.timer = setTimeout(() => this.fallback(), ms);
  }
  fallback() {
    if (this.connected || this.closed || !this.started) return;
    if (this.directOnly)
      return this.events.fail("直连未建立，已启用仅直连模式");
    if (this.relaySupplied) return this.events.fail("中继连接超时");
    if (this.relayRequested) return this.events.fail("中继服务未响应");
    this.relayRequested = true;
    this.events.status("直连未建立，正在请求限速中继");
    this.signal({ type: "relay" });
    this.arm(12000);
  }
  async allowRelay(servers) {
    if (
      this.directOnly ||
      !this.relayRequested ||
      this.closed ||
      (this.connected && !this.renewing)
    )
      return;
    if (this.pc.signalingState !== "stable") {
      this.deferredRelay = servers;
      return;
    }
    this.relaySupplied = true;
    this.renewing = false;
    clearTimeout(this.renewTimer);
    this.renewTimer = null;
    const expiry = servers
      .map((s) => Number(String(s.username ?? "").split(":", 1)[0]) * 1000)
      .filter((v) => v > Date.now());
    this.renewAt =
      (expiry.length ? Math.min(...expiry) : Date.now() + 3600000) - 300000;
    this.pc.setConfiguration({
      iceServers: servers,
      iceTransportPolicy: "all",
    });
    if (await this.offer(true)) this.arm(15000);
    this.observePath(this.selectedMode);
  }
  observePath(mode) {
    if (!mode || this.closed) return;
    this.selectedMode = mode;
    if (mode !== "relay") {
      clearTimeout(this.renewTimer);
      this.renewTimer = null;
      this.renewing = false;
      return;
    }
    if (!this.renewTimer && this.renewAt && !this.renewing) {
      this.renewTimer = setTimeout(
        () => this.renewRelay(),
        Math.max(0, this.renewAt - Date.now()),
      );
    }
  }
  renewRelay() {
    clearTimeout(this.renewTimer);
    this.renewTimer = null;
    if (this.closed || this.directOnly || this.selectedMode !== "relay") return;
    this.renewing = true;
    this.relayRequested = true;
    this.signal({ type: "relay" });
    this.renewTimer = setTimeout(() => this.renewRelay(), 30000);
  }
  async retryDirect() {
    if (!this.started || this.closed || this.pc.signalingState !== "stable")
      return;
    this.relayRequested = false;
    this.relaySupplied = false;
    this.deferredRelay = null;
    this.pc.setConfiguration({
      iceServers: this.directServers,
      iceTransportPolicy: "all",
    });
    if (await this.offer(true)) this.arm(8000);
  }
  iceChanged() {
    if (this.closed) return;
    if (this.connected) {
      clearTimeout(this.timer);
      this.events.status("已连接");
    } else if (this.pc.iceConnectionState === "failed") {
      if (this.control.readyState === "open") this.events.recover();
      else this.fallback();
    } else if (this.pc.iceConnectionState === "disconnected") {
      this.events.status("网络中断，正在恢复");
      clearTimeout(this.timer);
      this.timer = setTimeout(() => {
        if (!this.connected && !this.closed) this.events.recover();
      }, 3000);
    }
  }
  command(object) {
    if (this.closed || this.control.readyState !== "open")
      throw Error("控制通道尚未就绪");
    if (this.control.bufferedAmount > 256 * 1024)
      throw Error("控制链路繁忙，请稍后再试");
    this.control.send(JSON.stringify(object));
  }
  close() {
    this.closed = true;
    clearTimeout(this.timer);
    clearTimeout(this.renewTimer);
    this.control.close();
    this.file.close();
    this.pc.close();
  }
}
