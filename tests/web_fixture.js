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
  setInterval(paint, 75);
  const stream = canvas.captureStream(15);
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
      ch.onopen = () =>
        send(ch, { type: "display", width: 320, height: 180, generation: 1 });
      ch.onmessage = ({ data }) => {
        const m = JSON.parse(data);
        if (m.type === "touch" && m.action === "up" && m.generation === 1) {
          counter++;
          paint();
        }
        if (m.type === "quality") observed.quality = m;
        if (m.type === "text") {
          observed.text = m.text;
          send(ch, {
            type: "result",
            id: m.id,
            ok: true,
            message: "测试设备已收到文字",
          });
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
      pc = new RTCPeerConnection({
        iceServers: m.iceServers,
        iceTransportPolicy: relayTest ? "relay" : "all",
      });
      pc.addTrack(stream.getVideoTracks()[0], stream);
      pc.ondatachannel = (e) => dataChannel(e.channel);
      pc.onicecandidate = ({ candidate: c }) => {
        if (c?.candidate)
          void signal({
            type: "candidate",
            candidate: {
              candidate: c.candidate,
              sdpMid: c.sdpMid,
              sdpMLineIndex: c.sdpMLineIndex,
            },
          });
      };
      await signal({ type: "ready" });
    } else if (m.type === "relay") {
      pc.setConfiguration({
        iceServers: m.iceServers,
        iceTransportPolicy: relayTest ? "relay" : "all",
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
      await signal({ type: "answer", sdp: answer.sdp });
    } else if (m.type === "candidate") {
      if (relayTest && !m.candidate.candidate.includes(" typ relay ")) return;
      if (pc?.remoteDescription) await pc.addIceCandidate(m.candidate);
      else pending.push(m.candidate);
    } else if (m.type === "end") {
      pc?.close();
      pc = null;
    } else if (m.type === "error") throw Error("fixture signal " + m.code);
  };
};
