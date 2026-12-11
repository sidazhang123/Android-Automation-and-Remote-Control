// In-page diagnostics retain candidate categories only. SDP, addresses, ports
// and credentials are never included in the report.
export function addressClass(value) {
  const address = String(value || "").toLowerCase();
  if (address.endsWith(".local") || address.endsWith(".local.")) return "mDNS（地址族隐藏）";
  if (address.includes(":")) {
    let canonical;
    try { canonical = new URL("http://[" + address + "]/").hostname.slice(1, -1); }
    catch { return "地址未知"; }
    if (/^fe[89ab]/.test(canonical)) return "IPv6 链路本地";
    if (/^f[cd]/.test(canonical)) return "IPv6 ULA";
    if (/^::ffff:/.test(canonical)) return "IPv4 映射地址";
    if (/^[23]/.test(canonical) && !/^2001:db8:/.test(canonical)) return "IPv6 全球单播段";
    return "IPv6 其他";
  }
  if (/^\d{1,3}(?:\.\d{1,3}){3}$/.test(address) && address.split(".").every(octet => +octet <= 255)) {
    if (/^169\.254\./.test(address)) return "IPv4 链路本地";
    if (/^(?:10\.|192\.168\.|172\.(?:1[6-9]|2\d|3[01])\.)/.test(address)) return "IPv4 私网";
    return "IPv4";
  }
  return "地址未知";
}

function observeCandidate(candidate, previous = {}) {
  if (!candidate) return previous;
  const info = {...previous};
  const family = addressClass(candidate.address);
  if (family !== "地址未知" && (!family.startsWith("mDNS") || !info.family))
    info.family = family;
  if (["host", "srflx", "prflx", "relay"].includes(candidate.candidateType))
    info.kind = candidate.candidateType;
  const protocol = candidate.protocol?.toLowerCase();
  if (["tcp", "udp"].includes(protocol)) info.protocol = protocol.toUpperCase();
  if (["active", "passive", "so"].includes(candidate.tcpType)) info.tcpType = candidate.tcpType;
  return info;
}

function candidateLabel(info) {
  const role = info.protocol === "TCP" && info.tcpType ? " " + info.tcpType : "";
  return [info.kind || "未知类型", (info.protocol || "未知协议") + role, info.family || "地址未知"].join(" / ");
}

function parseCandidate(line) {
  const fields = line.trim().replace(/^a=/, "").split(/\s+/);
  if (!fields[0].startsWith("candidate:") || fields[6] !== "typ") return null;
  const tcp = fields.indexOf("tcptype");
  const ufrag = fields.indexOf("ufrag", 8);
  return {
    foundation: fields[0].slice(10), protocol: fields[2].toLowerCase(), priority: Number(fields[3]),
    candidateType: fields[7], address: fields[4], tcpType: tcp >= 0 ? fields[tcp+1] : undefined,
    usernameFragment: ufrag >= 0 ? fields[ufrag+1] : undefined,
  };
}

function signaledLabel(line) {
  const candidate = parseCandidate(line);
  return candidate && candidateLabel(observeCandidate(candidate));
}

function remoteHostKey(candidate, ufrag) {
  if (!ufrag || candidate?.candidateType !== "host" ||
      (candidate.usernameFragment != null && candidate.usernameFragment !== ufrag) ||
      typeof candidate.foundation !== "string" || !/^[A-Za-z0-9+/]{1,32}$/.test(candidate.foundation) ||
      !Number.isInteger(candidate.priority) || candidate.priority < 1 || candidate.priority > 0x7fffffff)
    return null;
  const proto = candidate.protocol?.toLowerCase();
  return ["udp", "tcp"].includes(proto) ? [candidate.foundation, candidate.priority, proto].join("|") : null;
}

const checkCounters = ["requestsSent", "responsesReceived", "requestsReceived", "responsesSent"];

function total(pairs, key) {
  const known = pairs.filter(pair => pair[key] !== undefined);
  if (!known.length) return "未提供";
  const sum = known.reduce((n, pair) => n + pair[key], 0);
  return known.length === pairs.length ? String(sum) : `${sum}（仅 ${known.length}/${pairs.length} 对有统计）`;
}

export function selectedPath(stats) {
  const rows = [...stats.values()];
  const video = rows.find(s => s.type === "inbound-rtp" && (s.kind || s.mediaType) === "video");
  const transport = stats.get(video?.transportId) || rows.find(s => s.type === "transport" && s.selectedCandidatePairId);
  const pair = stats.get(transport?.selectedCandidatePairId) || rows.find(s => s.type === "candidate-pair" && s.selected === true);
  return {video, pair, local:stats.get(pair?.localCandidateId), remote:stats.get(pair?.remoteCandidateId)};
}

export class DirectCheck {
  constructor() {
    this.signaled = {local:new Set(), remote:new Set()};
    this.rejected = new Map();
    this.checks = new Map();
    this.selected = null;
    this.remoteFamilies = new Map();
    this.cloudflareMappings = new Set();
    this.ice = "等待协商";
    this.firstFrame = null;
    this.control = false;
    this.ended = false;
  }
  candidate(side, line) {
    const label = signaledLabel(line);
    if (label) this.signaled[side].add(label);
  }
  localStunCandidate(candidate) {
    if (!this.cloudflareProbe || !/^stun:stun\.cloudflare\.com(?::3478)?$/i.test(candidate.url || "")) return;
    const offered = candidate.candidate && parseCandidate(candidate.candidate);
    if ((candidate.candidateType || candidate.type || offered?.candidateType) !== "srflx") return;
    const family = addressClass(candidate.address || offered?.address);
    if (!family.startsWith("IPv6") && !family.startsWith("IPv4")) return;
    this.cloudflareMappings.add(family.slice(0, 4));
  }
  remoteRejected(line) {
    const label = signaledLabel(line) || "未知候选";
    this.rejected.set(label, (this.rejected.get(label) || 0) + 1);
  }
  sdp(side, sdp) {
    for (const line of sdp.split(/\r?\n/)) {
      if (line.startsWith("a=candidate:")) this.candidate(side, line);
    }
  }
  acceptedAnswer(sdp) {
    // An initial bundled answer has one remote ICE generation. On renegotiation
    // or multiple credentials, leave the family unknown rather than mixing pairs.
    const fragments = new Set([...sdp.matchAll(/^a=ice-ufrag:([^\s]+)\s*$/gm)].map(m => m[1]));
    this.remoteFamilies.clear();
    this.remoteUfrag = this.remoteUfrag === undefined && fragments.size === 1 ? [...fragments][0] : null;
    for (const line of sdp.split(/\r?\n/))
      if (line.startsWith("a=candidate:")) this.acceptedRemote(line);
  }
  acceptedRemote(line) {
    const candidate = parseCandidate(line);
    const key = remoteHostKey(candidate, this.remoteUfrag);
    if (!key) return;
    const kind = addressClass(candidate.address);
    const family = /^IPv[46]/.test(kind) ? kind : null;
    // Repeated signaling for bundled media is normal. A conflicting class,
    // including a hostname, leaves this key permanently ambiguous.
    if (!this.remoteFamilies.has(key)) this.remoteFamilies.set(key, family);
    else if (this.remoteFamilies.get(key) !== family) this.remoteFamilies.set(key, null);
  }
  path(check) {
    let remote = check.remote;
    if (!remote.family) {
      const family = this.remoteFamilies.get(check.remoteKey);
      if (family) remote = {...remote, family: family + "（按远端信令匹配）"};
    }
    return candidateLabel(check.local) + " ↔ " + candidateLabel(remote);
  }
  stats(stats, ice) {
    this.ice = ice;
    const {pair:selected} = selectedPath(stats);
    for (const p of stats.values()) {
      if (this.cloudflareProbe && p.type === "local-candidate") this.localStunCandidate(p);
      if (p.type !== "candidate-pair") continue;
      // Counters in successive stats reports are cumulative for a candidate pair.
      const check = this.checks.get(p.id) || {};
      check.local = observeCandidate(stats.get(p.localCandidateId), check.local);
      const remote = stats.get(p.remoteCandidateId);
      check.remote = observeCandidate(remote, check.remote);
      if (remote) check.remoteKey = remote.type === "remote-candidate" ? remoteHostKey(remote, this.remoteUfrag) : null;
      for (const key of checkCounters) {
        if (Number.isFinite(p[key])) check[key] = Math.max(check[key] ?? 0, p[key]);
      }
      this.checks.set(p.id, check);
      if (selected?.id === p.id) this.selected = check;
    }
  }
  text() {
    const kinds = set => [...set].sort().join("；") || "尚未观察到";
    const pairs = [...this.checks.values()];
    const groups = new Map();
    for (const pair of pairs) {
      const path = this.path(pair);
      if (!groups.has(path)) groups.set(path, []);
      groups.get(path).push(pair);
    }
    const breakdown = [];
    if (groups.size) {
      breakdown.push("分组（控制端 ↔ Redmi）　候选对数 · 请求发出 / 响应收到 / 请求收到 / 响应发出");
      for (const [path, members] of groups) {
        breakdown.push(path + "　" + members.length + " 对 · " + checkCounters.map(key => total(members, key)).join(" / "));
      }
    }
    return [
      "公网仅直连 · " + (this.ended ? "本次已结束" : "本次进行中"),
      "ICE 状态　" + this.ice,
      "本机发出的候选种类　" + kinds(this.signaled.local),
      ...(this.cloudflareProbe ? ["控制端 Cloudflare STUN 映射　" +
        (this.cloudflareMappings.size ? [...this.cloudflareMappings].sort().join("、") : "未观察到可归属的映射（地址族待确认）")] : []),
      "手机发来的候选种类　" + kinds(this.signaled.remote),
      "浏览器添加远端增量候选报错　" + ([...this.rejected].map(([label,count]) => label + " × " + count).join("；") || "0 次"),
      "连接检查　" + pairs.length + " 个候选对；请求发出 / 响应收到　" + total(pairs, "requestsSent") + " / " + total(pairs, "responsesReceived"),
      ...breakdown,
      "最近选中的路径　" + (this.selected ? this.path(this.selected) : "尚未选中"),
      "控制通道曾打开　" + (this.control ? "是" : "否"),
      "实际显示首帧　" + (this.firstFrame === null ? "未观察到" : this.firstFrame.toFixed(2) + " 秒（从点击连接起）"),
    ].join("\n");
  }
}
