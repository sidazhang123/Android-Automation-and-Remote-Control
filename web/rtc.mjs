// 浏览器端的会话、路径和接收体验监测。传输层码率控制由 WebRTC 执行。
import {addressClass, selectedPath} from "./direct-check.mjs";

export const profiles = Object.freeze({
  direct: { longEdge: 800, fps: 15, bitrate: 700000 },
  relay: { longEdge: 800, fps: 12, bitrate: 600000 },
  scrolling: { longEdge: 800, fps: 15, bitrate: 1000000 },
  weak: { longEdge: 640, fps: 8, bitrate: 300000 },
  weaker: { longEdge: 640, fps: 6, bitrate: 220000 },
  poor: { longEdge: 640, fps: 4, bitrate: 150000 },
});

// Presentation can legitimately stop on a static Android screen. Start a stall
// timer only when input, new RTP video or the sender's counters indicate work.
export class VideoRecovery {
  constructor() {
    this.presentations = 0;
    this.waitingSince = null;
    this.attempts = 0;
    this.nextAttempt = 0;
    this.lowUntil = 0;
    this.pendingTailFrames = 0;
  }
  presented() {
    this.presentations++;
    this.decodingWithoutRender = false;
    // A forced keyframe may show exactly the same Android SurfaceTexture.
    if (this.inputProbe && this.inputProbe.source === this.sourceChanges) return false;
    this.inputProbe = null;
    this.finishWait();
    return true;
  }
  finishWait() {
    this.waitingSince = null;
    this.attempts = 0;
    this.nextAttempt = 0;
  }
  expect(now) {
    if (this.waitingSince === null) {
      this.finishWait();
      this.waitingSince = now;
    }
  }
  input(now) {
    this.expect(now);
    if (!this.inputProbe && this.senderAtFrame != null && now - this.healthTime <= 6000 &&
        this.sourceChanges !== this.reboundSource) {
      this.inputProbe = {source: this.sourceChanges, frame: this.presentations};
    }
  }
  observeSender(sourceChanges, encodedFrames, now) {
    if (![sourceChanges, encodedFrames].every(n => Number.isSafeInteger(n) && n >= 0)) return;
    if (this.senderAtFrame != null) {
      const shown = this.presentations - this.senderAtFrame;
      const encoded = encodedFrames - this.encodedFrames;
      const changes = sourceChanges - this.sourceChanges;
      if (encoded < 0 || changes < 0) {
        this.pendingTailFrames = 0;
        this.refreshedSource = undefined;
      } else if (sourceChanges !== this.refreshedSource) {
        // An earlier frame can be presented in the same poll interval as a
        // lost burst. Allow late frames to catch up. Once the sender settles,
        // verify a remaining deficit with one refresh of that screen revision.
        this.pendingTailFrames = Math.max(0, this.pendingTailFrames + encoded - shown);
        if ((!shown && (encoded || changes)) || (!encoded && !changes && this.pendingTailFrames))
          this.expect(now);
      }
    }
    this.senderAtFrame = this.presentations;
    this.sourceChanges = sourceChanges;
    this.encodedFrames = encodedFrames;
    this.healthTime = now;
    if (this.inputProbe && sourceChanges !== this.inputProbe.source &&
        this.presentations > this.inputProbe.frame) {
      const recovering = this.attempts > 0;
      this.inputProbe = null;
      this.finishWait();
      return recovering;
    }
  }
  observeInbound(video, now) {
    if (!video) return;
    if (this.inboundId === video.id && this.inboundAtFrame === this.presentations) {
      if (video.framesDecoded > this.decoded) this.decodingWithoutRender = true;
      if (this.decodingWithoutRender || video.packetsReceived > this.packets) this.expect(now);
    }
    this.inboundId = video.id;
    this.inboundAtFrame = this.presentations;
    this.decoded = video.framesDecoded;
    this.packets = video.packetsReceived;
  }
  suspend() {
    this.finishWait();
    this.senderAtFrame = null;
    this.pendingTailFrames = 0;
    this.refreshedSource = undefined;
    this.inputProbe = null;
    this.reboundSource = undefined;
    this.inboundAtFrame = null;
    this.decodingWithoutRender = false;
  }
  next(now) {
    if (!this.presentations) this.expect(now);
    if (this.waitingSince === null || now < this.nextAttempt ||
        (this.presentations && now - this.waitingSince < 2200)) return null;
    if (this.attempts === 3) {
      this.nextAttempt = now + 30000;
      return "restart";
    }
    if (this.presentations) this.lowUntil = now + 12000;
    this.pendingTailFrames = 0;
    this.refreshedSource = this.sourceChanges;
    if (this.inputProbe && this.attempts === 0) {
      // Health samples and rendered frames arrive independently. Start the
      // check against the latest known source when soliciting a repeat.
      this.inputProbe.source = this.sourceChanges;
      this.inputProbe.frameAtRefresh = this.presentations;
    }
    if (this.inputProbe && this.attempts === 1 && this.presentations > this.inputProbe.frameAtRefresh)
      this.attempts = 2; // The first keyframe arrived with the same source revision.
    this.attempts++;
    this.nextAttempt = now + [2000, 4000, 8000][this.attempts - 1];
    if (this.attempts === 3 && this.inputProbe) {
      // A tap can legitimately leave the display unchanged. Verify this
      // revision with one deeper refresh. Replayed frames alone do not
      // justify reconnecting an otherwise working session.
      this.reboundSource = this.sourceChanges;
      if (this.presentations > this.inputProbe.frame) this.waitingSince = null;
      this.inputProbe = null;
    }
    return this.attempts === 3 ? "rebind" : "refresh";
  }
}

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

// 对同一视频流的相邻统计做差，静止画面、切流和缺失计数均不推算为丢包。
export function readMetrics(stats, last) {
  const {video, pair, local, remote} = selectedPath(stats);
  const relayed =
    local?.candidateType === "relay" || remote?.candidateType === "relay";
  const known = Boolean(local?.candidateType && remote?.candidateType);
  let path = "正在核实路径";
  if (relayed) path = "服务器中继";
  else if (known) {
    if (
      local.candidateType === "host" &&
      remote.candidateType === "host" &&
      [/^169\.254\./, /^fe[89ab][0-9a-f]:/i].some(
        (pattern) =>
          pattern.test(local.address || "") &&
          pattern.test(remote.address || ""),
      )
    )
      path = "局域网直连（链路本地地址）";
    else {
      const families = [local.address, remote.address].map(addressClass);
      // 地址被浏览器隐藏或两端地址族不一致时，仅显示能确认的连接方式。
      path = families.every(v => v.startsWith("IPv6")) ? "IPv6 直连" :
        families.every(v => v.startsWith("IPv4")) ? "IPv4 直连" : "直连";
    }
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
  // 两项都是累计值。只计算本轮实际出队帧的平均驻留时间，单位毫秒。
  const emitted = elapsed > 0 ? video.jitterBufferEmittedCount - last.jitterBufferEmittedCount : 0;
  const delay = emitted >= 3 ? video.jitterBufferDelay - last.jitterBufferDelay : NaN;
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
    bufferMs: delay >= 0 ? (delay * 1000) / emitted : null,
    pairId: pair?.id,
    video,
  };
}

// 选择默认或手动目标，仅在链路拥塞时对两种路径使用相同的保护档位。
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
          : requested;
  return {
    longEdge: Math.min(requested.longEdge, max.longEdge),
    fps: Math.min(requested.fps, max.fps),
    bitrate: Math.min(requested.bitrate, max.bitrate),
  };
}

const grades = ["normal", "weak", "weaker", "poor"];

// 每秒一次的应用层调节只改变画质目标和文件让行状态，不把静屏低码率当作带宽不足。
export class LinkQuality {
  level = 0;
  paused = false;
  good = 0;
  bad = 0;
  severe = 0;
  baseline = Infinity;
  pairId = null;

  // 返回当前保护档位，供自动和手动画质共用。
  get grade() { return grades[this.level]; }

  // 输入本次接收统计。换路时重新测量时延，缺少有效样本时保持原档。
  sample({ pairId, rtt, loss, bufferMs }) {
    if (pairId && pairId !== this.pairId) {
      this.pairId = pairId;
      this.baseline = Infinity;
      this.good = this.bad = this.severe = 0;
    }
    if (![rtt, loss, bufferMs].some(Number.isFinite)) return;
    // 跟踪本路径低时延基线，缓慢遗忘历史低点，提前发现排队。
    const hasRtt = Number.isFinite(rtt);
    if (hasRtt) this.baseline = Math.min(rtt, this.baseline + 1);
    const rise = hasRtt ? rtt - this.baseline : 0;
    const severe = rtt > 650 || loss >= 0.12 || rise >= 300 || bufferMs >= 300;
    const weak = rtt > 350 || loss >= 0.05 || rise >= 100 || bufferMs >= 150;
    if (weak) {
      this.paused = true;
      this.good = 0;
      this.bad++;
      this.severe = severe ? this.severe + 1 : 0;
      if (this.severe >= 2) this.level = 3;
      else if (this.bad >= 3) {
        const worse = rtt > 480 || loss >= 0.08 || rise >= 200 || bufferMs >= 220;
        this.level = Math.max(this.level, worse ? 2 : 1);
      }
      return;
    }
    this.bad = this.severe = 0;
    this.good++;
    // 短时波动只暂停文件。持续拥塞后逐档回升，恢复正常画质并稳定后才重启文件。
    if (this.level && this.good >= 5) {
      this.level--;
      this.good = 0;
    }
    if (!this.level && this.good >= 3) this.paused = false;
  }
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

function onlyTurnServers(servers) {
  const turn = servers.flatMap(server => {
    const urls = [].concat(server.urls || []).filter(url => /^turns?:/i.test(url));
    return urls.length ? [{...server, urls}] : [];
  });
  if (!turn.length) throw Error("服务器未提供可用中继");
  return turn;
}

function relayRenewalTime(servers) {
  const expiry = servers
    .map(s => Number(String(s.username ?? "").split(":", 1)[0]) * 1000)
    .filter(value => value > Date.now());
  return (expiry.length ? Math.min(...expiry) : Date.now() + 3600000) - 300000;
}

// RTCStats 仅传四个探测方向的数值。SDP、候选行及地址保留在协议自身的协商路径。
const relayCheckFields = [
  ["requestsSent", "check-sent"], ["requestsReceived", "check-received"],
  ["responsesReceived", "response-received"], ["responsesSent", "response-sent"],
];

export class PeerSession {
  constructor(session, send, callbacks, directCheck = null) {
    this.id = session.sessionId;
    this.directCheck = directCheck;
    this.directOnly = Boolean(directCheck || session.directOnly);
    this.relayOnly = !this.directOnly && session.relayOnly === true;
    this.relayGate = this.relayOnly && session.relayGate === true;
    this.gateStarting = this.relayGate;
    this.signal = (message) => send({ ...message, sessionId: this.id });
    this.events = callbacks;
    const initialServers = session.iceServers || [];
    this.directServers = this.relayOnly ? [] : initialServers;
    if (directCheck)
      this.directServers = this.directServers.flatMap(server => {
        const urls = [].concat(server.urls || []).filter(url => /^stuns?:/i.test(url));
        return urls.length ? [{urls}] : [];
      });
    const iceServers = this.relayOnly ? onlyTurnServers(initialServers) : this.directServers;
    const config = {iceServers, iceTransportPolicy: this.relayOnly ? "relay" : "all"};
    if (this.relayGate) {
      // 在等待手机初始化的同时申请 TURN 地址；不支持候选池的浏览器立即通过 offer 启动收集。
      try {
        this.pc = new RTCPeerConnection({...config, iceCandidatePoolSize: 1});
        this.poolSize = 1;
      }
      catch { this.pc = new RTCPeerConnection(config); }
    } else this.pc = new RTCPeerConnection(config);
    this.pending = [];
    this.relayRequested = false;
    this.relaySupplied = this.relayOnly;
    this.selectedMode = null;
    this.renewing = false;
    this.renewAt = this.relayOnly ? relayRenewalTime(iceServers) : 0;
    this.closed = false;
    this.diagnoseRelay = session.relayDiagnostics === true && !this.directOnly;
    this.relayEvidence = new Map();
    this.relayTotals = new Map();
    this.relayErrors = new Set();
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
      if (this.closed) return;
      if (!e.candidate?.candidate) {
        if (!e.candidate || this.pc.iceGatheringState === "complete") this.relayGathered();
        return;
      }
      const { candidate, sdpMid, sdpMLineIndex } = e.candidate;
      if (e.candidate.type === "relay" || /\styp relay(?:\s|$)/i.test(candidate)) this.relayEvent("local-relay");
      this.signal({
        type: "candidate",
        candidate: { candidate, sdpMid, sdpMLineIndex },
      });
      this.directCheck?.candidate("local", candidate);
      if (this.directCheck?.cloudflareProbe) this.directCheck.localStunCandidate(e.candidate);
    };
    this.pc.onicegatheringstatechange = () => {
      if (this.pc.iceGatheringState === "complete") this.relayGathered();
    };
    this.pc.onicecandidateerror = e => {
      this.relayEvent("candidate-error", Number.isInteger(e.errorCode) ? e.errorCode : 0);
    };
    this.pc.oniceconnectionstatechange = () => this.iceChanged();
    this.control.onopen = () => {
      this.relayEvent("control-open");
      callbacks.controlOpen();
    };
    this.control.onclose = () => {
      if (!this.closed && !(this.directCheck && !this.directCheck.control)) callbacks.controlClose();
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
  // 仅在协调器支持且本次已配置 TURN 时上报固定阶段与整数，信令异常不会影响控制。
  relayEvent(stage, value = 1) {
    if (!this.diagnoseRelay || !this.relaySupplied || this.closed ||
        !Number.isFinite(value) || value < 0) return;
    value = Math.min(65535, Math.floor(value));
    if (this.relayEvidence.get(stage) === value) return;
    if (stage === "candidate-error" && (this.relayErrors.has(value) || this.relayErrors.size >= 8)) return;
    try {
      this.signal({type: "relay-diag", stage, value});
      this.relayEvidence.set(stage, value);
      if (stage === "candidate-error") this.relayErrors.add(value);
    } catch { /* 信令可能已断开，沿用会话自身的断开处理。 */ }
  }
  // 记录本轮收集完成时可用的候选对，浏览器可能同时触发空候选和 complete。
  relayGathered() {
    this.relayEvent("gather-done");
    this.sampleRelayStats();
  }
  // 采集快速失败前的快照；与状态回调并发时合并，不等待统计才允许结束会话。
  async sampleRelayStats(final = false) {
    if (!this.diagnoseRelay || !this.relaySupplied || this.closed || !this.pc.getStats) return;
    this.finalRelaySample ||= final;
    if (this.relaySampling) return;
    this.relaySampling = true;
    try {
      const stats = await this.pc.getStats();
      this.observeRelayStats(stats, this.finalRelaySample);
    } catch { /* 浏览器可能已经关闭 PeerConnection。 */ }
    finally {
      this.relaySampling = false;
      this.finalRelaySample = false;
    }
  }
  // 对已知中继候选对按方向合计。缺失字段不报；零值表示浏览器实际提供了零。
  observeRelayStats(stats, final = false) {
    if (!this.diagnoseRelay || !this.relaySupplied || this.closed ||
        (!final && this.connected && this.relayEvidence.has("first-frame") && this.relayEvidence.has("pair-succeeded"))) return;
    const pairs = [];
    for (const row of stats.values()) {
      if (row.candidateType === "relay") {
        if (row.type === "local-candidate") this.relayEvent("local-relay");
        if (row.type === "remote-candidate") this.relayEvent("remote-relay");
      }
      if (row.type === "candidate-pair" && (this.relayOnly ||
          stats.get(row.localCandidateId)?.candidateType === "relay" ||
          stats.get(row.remoteCandidateId)?.candidateType === "relay")) pairs.push(row);
    }
    if (pairs.length || !this.relayEvidence.has("pair-stats")) this.relayEvent("pair-stats", pairs.length ? 1 : 0);
    if (pairs.some(pair => pair.state === "succeeded")) this.relayEvent("pair-succeeded");
    for (const [field, stage] of relayCheckFields) {
      let total = 0;
      let known = false;
      for (const pair of pairs) {
        if (!Number.isFinite(pair[field]) || pair[field] < 0) continue;
        total += pair[field];
        known = true;
      }
      if (!known) continue;
      this.relayTotals.set(stage, Math.max(this.relayTotals.get(stage) || 0, total));
      const previous = this.relayEvidence.get(stage);
      if (previous === undefined || (total > previous && (previous === 0 || final))) {
        this.relayEvent(stage, total);
      }
    }
  }
  // 结束消息发出前同步提交最近已取到的各方向计数，避免新异步回调晚于 teardown。
  flushRelayStats() {
    for (const [stage, value] of this.relayTotals) this.relayEvent(stage, value);
  }
  async offer(restart = false) {
    if (this.closed || this.pc.signalingState !== "stable") return false;
    const offer = await this.pc.createOffer({ iceRestart: restart });
    if (this.closed) return false;
    await this.pc.setLocalDescription(offer);
    if (this.closed) return false;
    this.signal({ type: "offer", sdp: offer.sdp });
    if (/^a=candidate:[^\r\n]*\styp relay(?:\s|$)/mi.test(offer.sdp)) this.relayEvent("local-relay");
    this.sampleRelayStats();
    this.directCheck?.sdp("local", offer.sdp);
    return true;
  }
  async start() {
    if (this.started) return;
    this.started = true;
    if (await this.offer() && !this.relayGate) this.armInitialTimeout();
  }
  armInitialTimeout() {
    this.arm(this.relayOnly ? 15000 : this.directCheck ? 40000 : 8000);
  }
  async answer(sdp) {
    if (this.pc.signalingState !== "have-local-offer") return;
    if (/^a=candidate:[^\r\n]*\styp relay(?:\s|$)/mi.test(sdp)) this.relayEvent("remote-relay");
    if (this.directCheck) {
      this.directCheck.sdp("remote", sdp);
      if (/^a=candidate:[^\r\n]*\styp relay(?:\s|$)/mi.test(sdp))
        throw Error("仅直连诊断收到中继候选，本次已停止");
    }
    await this.pc.setRemoteDescription({ type: "answer", sdp });
    this.directCheck?.acceptedAnswer(sdp);
    for (const c of this.pending.splice(0)) await this.addCandidate(c);
    if (this.deferredRelay && !this.closed) {
      const servers = this.deferredRelay;
      this.deferredRelay = null;
      await this.allowRelay(servers);
    }
  }
  async addCandidate(c) {
    if (!c?.candidate || this.closed) return;
    if (/\styp relay(?:\s|$)/i.test(c.candidate)) this.relayEvent("remote-relay");
    if (this.directCheck) {
      this.directCheck.candidate("remote", c.candidate);
      if (/\styp relay(?:\s|$)/i.test(c.candidate)) return;
    }
    if (!this.pc.remoteDescription) {
      if (this.pending.length < 256) this.pending.push(c);
      return;
    }
    try {
      await this.pc.addIceCandidate(c);
      this.directCheck?.acceptedRemote(c.candidate);
    } catch (err) {
      if (err.name !== "OperationError") throw err;
      this.directCheck?.remoteRejected(c.candidate);
    }
  }
  arm(ms) {
    clearTimeout(this.timer);
    clearTimeout(this.relaySampleTimer);
    // 在原有截止前预留一次取证；原截止和后续重试策略保持原值。
    if (this.diagnoseRelay && this.relaySupplied)
      this.relaySampleTimer = setTimeout(() => this.sampleRelayStats(true), Math.max(0, ms - 300));
    this.timer = setTimeout(() => this.fallback(), ms);
  }
  fallback() {
    if (this.connected || this.closed || !this.started) return;
    if (this.directOnly)
      return this.events.fail("直连未建立，已启用仅直连模式");
    if (this.relaySupplied) return this.events.fail("中继连接超时");
    if (this.relayRequested) return this.events.fail("中继服务未响应");
    this.relayRequested = true;
    this.events.status("直连未建立，正在请求中继");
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
    const iceServers = this.relayOnly ? onlyTurnServers(servers) : servers;
    this.renewAt = relayRenewalTime(iceServers);
    this.pc.setConfiguration({
      iceServers,
      iceTransportPolicy: this.relayOnly ? "relay" : "all",
      ...(this.poolSize ? {iceCandidatePoolSize: this.poolSize} : {}),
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
  async restartForNetworkChange() {
    if (this.gateStarting) {
      this.noteStartupIssue(6);
      this.events.status("网络已变化，正在等待本轮中继连接");
      return;
    }
    if (!this.started || this.closed || this.pc.signalingState !== "stable")
      return;
    if (!this.relayOnly) {
      this.relayRequested = false;
      this.relaySupplied = false;
      this.deferredRelay = null;
      this.pc.setConfiguration({ iceServers: this.directServers, iceTransportPolicy: "all" });
    }
    if (await this.offer(true)) this.armInitialTimeout();
  }
  iceChanged() {
    if (this.closed) return;
    if (this.pc.iceConnectionState === "checking") {
      this.relayEvent("ice-checking");
      this.sampleRelayStats();
    } else if (this.pc.iceConnectionState === "failed") {
      this.relayEvent("ice-failed");
      this.flushRelayStats();
    }
    if (this.gateStarting && ["failed", "disconnected"].includes(this.pc.iceConnectionState)) {
      this.noteStartupIssue(this.pc.iceConnectionState === "failed" ? 1 : 2);
      this.events.status("中继暂未连通，等待本轮连接结果");
      return;
    }
    if (this.connected) {
      this.relayEvent("ice-connected");
      this.sampleRelayStats();
      clearTimeout(this.relaySampleTimer);
      clearTimeout(this.timer);
      this.events.status(this.gateStarting ? "中继已连通，等待控制和画面" : "已连接");
    } else if (this.directCheck && !this.directCheck.control) {
      // Keep the diagnostic timer while waiting for late trickled candidates.
      if (this.pc.iceConnectionState === "failed")
        this.events.status("ICE 暂未连通，等待剩余直连观察时间");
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
  // 记录首次可恢复的启动异常，严格限定为协议约定的数值，不混入本地错误或地址。
  noteStartupIssue(value) {
    if (!this.gateStarting || this.relayEvidence.has("web-start-issue")) return;
    this.relayEvent("web-start-issue", value);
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
    clearTimeout(this.relaySampleTimer);
    clearTimeout(this.renewTimer);
    this.control.close();
    this.file.close();
    this.pc.close();
  }
}
