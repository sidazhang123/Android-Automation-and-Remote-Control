// Evaluated in a dedicated Chrome page by web_e2e.py; no real device data.
async () => {
  const canvas = document.createElement("canvas");
  canvas.width = 320;
  canvas.height = 180;
  document.body.append(canvas);
  const ctx = canvas.getContext("2d");
  let counter = 0,
    sessionId = "",
    pc,
    pending = [];
  // 仅在直接中继回归中延后或抑制模拟手机的候选上报，RTC 与 TURN 仍真实运行。
  let gated = false;
  const files = new Map(),
    encoder = new TextEncoder();
  files.set(
    "设备样本.txt",
    encoder.encode("来自 Chrome 测试设备\n".repeat(2500)),
  );
  const observed = {
    uploaded: null,
    downloaded: null,
    quality: null,
    text: null,
  };
  function paint() {
    ctx.fillStyle = "#263a42";
    ctx.fillRect(0, 0, 320, 180);
    for (let i = 0; i < 10; i++) {
      ctx.fillStyle = (counter >> i) & 1 ? "#fff" : "#000";
      ctx.fillRect(10 + 28 * i, 10, 24, 26);
    }
    ctx.font = "32px sans-serif";
    ctx.fillStyle = "#f4fcfa";
    ctx.fillText("RTC  " + counter, 15, 110);
  }
  paint();
  const frameTest = !!window.frameRecoveryFixture;
  if (!frameTest) setInterval(paint, 75);
  const stream = canvas.captureStream(frameTest ? 0 : 15);
  const track = stream.getVideoTracks()[0];
  let sender, refreshSequence = 0, stalled = false, changes = 0;
  observed.refreshes = 0;
  observed.healthPolls = 0;
  observed.generatedKeys = 0;
  function publish() { if(frameTest) track.requestFrame(); paint(); }
  if (frameTest) {
    window.advanceMarker = () => { changes++; counter++; if(!stalled) publish(); return counter; };
    window.stallCapture = () => { stalled = true; };
  }
  async function refreshVideo() {
    const sequence = ++refreshSequence;
    const current = sender;
    const active = () => sequence === refreshSequence;
    async function keyframes() {
      const stats = await current.getStats();
      const video = [...stats.values()].find(s => s.type === "outbound-rtp" && s.kind === "video");
      return video?.keyFramesEncoded || 0;
    }
    const before = await keyframes();
    if (!active()) return;
    if (!current.track) await current.replaceTrack(track);
    // W3C WebRTC Extensions provides a sender-side keyframe request. Confirm
    // encoder output via getStats: setParameters resolves before encoding.
    for (const delay of [180, 340, 530, 250]) {
      if (!active()) return;
      const params = current.getParameters();
      await current.setParameters(params, {
        encodingOptions: params.encodings.map(() => ({keyFrame: true})),
      });
      if (!active()) return;
      publish();
      await new Promise(resolve => setTimeout(resolve, delay));
      if (!active()) return;
      if (await keyframes() > before) {
        if (active()) observed.generatedKeys++;
        return;
      }
    }
  }
  const relayTest = !!window.relayFixture;
  const signal = (m) => window.toCoordinator({ ...m, sessionId });
  const send = (ch, m) => ch.send(JSON.stringify(m));
  async function digest(data) {
    const bytes = new Uint8Array(await crypto.subtle.digest("SHA-256", data));
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  }
  function dataChannel(ch) {
    ch.binaryType = "arraybuffer";
    let file = null,
      chain = Promise.resolve();
    if (ch.label === "control") {
      ch.onopen = () => {
        send(ch, { type: "display", width: 320, height: 180, generation: 1 });
        if (window.shutdownFixture) {
          window.advertiseShutdown = () => send(ch, {type: "capabilities", shutdown: true});
          window.endFixtureSession = () => signal({type: "end"});
        }
      };
      ch.onmessage = ({ data }) => {
        const m = JSON.parse(data);
        if (window.shutdownFixture && m.type === "shutdown") {
          observed.shutdowns ??= [];
          observed.shutdowns.push({id: m.id, sessionId});
          send(ch, {type: "result", id: m.id, ok: true, message: "模拟设备已收到关机请求"});
        }
        if (frameTest && m.type === "video-refresh") {
          observed.refreshes++;
          stalled = false;
          refreshVideo().catch(e => window.fixtureErrors.push(String(e)));
        }
        if (frameTest && m.type === "video-health") {
          observed.healthPolls++;
          pc.getStats().then(stats => {
            const v = [...stats.values()].find(x => x.type==="outbound-rtp" && x.kind==="video");
            if(ch.readyState==="open") send(ch,{type:"video-health",sourceChanges:changes,
              encodedFrames:v?.framesEncoded||0,keyFrames:v?.keyFramesEncoded||0});
          }).catch(e => window.fixtureErrors.push(String(e)));
        }
        if (m.type === "touch" && m.action === "up" && m.generation === 1) {
          counter++;
          paint();
        }
        if (m.type === "quality") observed.quality = m;
        if (m.type === "text") {
          observed.text = m.text;
          const reply = (ok, message) => send(ch, {type: "result", id: m.id, ok, message});
          if (window.holdTextReply) {
            window.replyToText = (ok, message) => {
              window.replyToText = null;
              reply(ok, message);
            };
          } else reply(true, "测试设备已收到文字");
        }
      };
    } else if (ch.label === "file") {
      ch.onmessage = ({ data }) => {
        chain = chain
          .then(async () => {
            if (typeof data !== "string") {
              file.chunks.push(new Uint8Array(data));
              return;
            }
            const m = JSON.parse(data);
            if (m.type === "list")
              send(ch, {
                type: "listing",
                items: [...files].map(([name, v]) => ({
                  name,
                  size: v.length,
                })),
              });
            if (m.type === "put") {
              file = { name: m.name, size: m.size, chunks: [] };
              send(ch, { type: "ready" });
            }
            if (m.type === "finish" && file) {
              const bytes = new Uint8Array(
                  await new Blob(file.chunks).arrayBuffer(),
                ),
                hash = await digest(bytes);
              if (bytes.length !== file.size || hash !== m.sha256)
                throw Error("fixture upload integrity");
              files.set(file.name, bytes);
              observed.uploaded = hash;
              file = null;
              send(ch, { type: "done", sha256: hash });
            }
            if (m.type === "get") {
              const bytes = files.get(m.name);
              if (!bytes) throw Error("fixture missing file");
              send(ch, { type: "begin", name: m.name, size: bytes.length });
              for (let i = 0; i < bytes.length; i += 16384)
                ch.send(bytes.subarray(i, i + 16384));
              send(ch, { type: "finish", sha256: await digest(bytes) });
            }
            if (m.type === "done") observed.downloaded = m.sha256;
            if (m.type === "cancel") file = null;
          })
          .catch((e) => window.fixtureErrors.push(String(e)));
      };
    }
  }
  window.fixtureErrors = [];
  window.fixtureState = () => observed;
  window.fixtureStats = async () => {
    if (!pc) return {};
    const stats = await pc.getStats(),
      all = [...stats.values()];
    const s = all.find((r) => r.type === "outbound-rtp" && r.kind === "video");
    const transport = stats.get(s?.transportId),
      pair = stats.get(transport?.selectedCandidatePairId);
    return {
      frames: s?.framesEncoded,
      keyFrames: s?.keyFramesEncoded,
      bytes: s?.bytesSent,
      codec: stats.get(s?.codecId)?.mimeType,
      pairState: pair?.state,
      local: stats.get(pair?.localCandidateId)?.candidateType,
      relayProtocol: stats.get(pair?.localCandidateId)?.relayProtocol,
      remote: stats.get(pair?.remoteCandidateId)?.candidateType,
    };
  };
  window.fromCoordinator = async (m) => {
    if (m.type === "session") {
      sessionId = m.sessionId;
      pending = [];
      gated = m.relayOnly === true && m.relayGate === true;
      pc = new RTCPeerConnection({
        iceServers: gated ? m.iceServers : m.iceServers.flatMap(server => {
          const urls = [].concat(server.urls).filter(url => /^stuns?:/i.test(url));
          return urls.length ? [{ ...server, urls }] : [];
        }),
        iceTransportPolicy: relayTest ? "relay" : "all",
        iceCandidatePoolSize: gated ? 1 : 0,
      });
      sender = pc.addTrack(track, stream);
      if (frameTest) await sender.replaceTrack(null);
      pc.ondatachannel = (e) => dataChannel(e.channel);
      pc.onicecandidate = ({ candidate: c }) => {
        if (!c?.candidate) return;
        const original = pc;
        const publish = () => {
          if (pc !== original) return;
          void signal({
            type: "candidate",
            candidate: {
              candidate: c.candidate,
              sdpMid: c.sdpMid,
              sdpMLineIndex: c.sdpMLineIndex,
            },
          });
        };
        if (gated && window.fixtureRelayMode === "missing") return;
        if (gated && window.fixtureRelayMode === "late") setTimeout(publish, 1800);
        else publish();
      };
      await signal({ type: "ready" });
    } else if (m.type === "relay") {
      if (gated && pc.signalingState === "stable" && !pc.localDescription) return;
      pc.setConfiguration({
        iceServers: m.iceServers,
        iceTransportPolicy: relayTest ? "relay" : "all",
        iceCandidatePoolSize: gated ? 1 : 0,
      });
    } else if (m.type === "offer") {
      const sdp = relayTest
        ? m.sdp
            .split("\r\n")
            .filter(
              (s) => !s.startsWith("a=candidate:") || s.includes(" typ relay "),
            )
            .join("\r\n")
        : m.sdp;
      await pc.setRemoteDescription({ type: "offer", sdp });
      for (const c of pending) await pc.addIceCandidate(c);
      pending = [];
      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);
      const held = gated && ["missing","late"].includes(window.fixtureRelayMode);
      // 池化候选可能只随 SDP 出现，也经同样的夹具延迟单独交给协调服务。
      if (held && window.fixtureRelayMode === "late") {
        const original = pc;
        let mid = "", index = -1;
        for (const section of pc.localDescription.sdp.split(/(?=^m=)/m).slice(1)) {
          index++;
          mid = section.match(/^a=mid:([^\r\n]+)/m)?.[1] || String(index);
          for (const match of section.matchAll(/^a=(candidate:[^\r\n]* typ relay[^\r\n]*)/gm)) {
            const candidate = {candidate:match[1], sdpMid:mid, sdpMLineIndex:index};
            setTimeout(() => { if (pc === original) void signal({type:"candidate", candidate}); }, 1800);
          }
        }
      }
      const answerSDP = held ? answer.sdp.replace(/^a=(?:candidate:[^\r\n]*|end-of-candidates)\r?\n/gm, "") : answer.sdp;
      await signal({ type: "answer", sdp: answerSDP });
    } else if (m.type === "candidate") {
      if (relayTest && !m.candidate.candidate.includes(" typ relay ")) return;
      if (pc?.remoteDescription) await pc.addIceCandidate(m.candidate);
      else pending.push(m.candidate);
    } else if (m.type === "end") {
      pc?.close();
      refreshSequence++;
      pc = null;
    } else if (m.type === "error") throw Error("fixture signal " + m.code);
  };
};
