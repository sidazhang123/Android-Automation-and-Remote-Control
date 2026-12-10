import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import {
  PeerSession,
  videoPoint,
  readMetrics,
  effectiveQuality,
  fileBudget,
  GestureMotion,
} from "./rtc.mjs";
import { Sha256, FileTransfer, validName } from "./files.mjs";
import { parsePairCode, pairedTarget } from "./pairing.mjs";

test("letterbox, portrait, edge capture and zero-sized video", () => {
  const r = { left: 0, top: 0, width: 600, height: 400 };
  assert.deepEqual(videoPoint(r, 100, 200, 300, 200), { x: 0.5, y: 0.5 });
  assert.equal(videoPoint(r, 100, 200, 195, 100), null);
  assert.deepEqual(videoPoint(r, 100, 200, 195, 100, true), { x: 0, y: 0.25 });
  assert.equal(videoPoint(r, 0, 200, 50, 20), null);
});
test("selected pair wins over other nominated pairs; both directions detect TURN", () => {
  const stats = new Map([
    ["transport", { type: "transport", selectedCandidatePairId: "actual" }],
    [
      "old",
      { type: "candidate-pair", nominated: true, localCandidateId: "turn" },
    ],
    [
      "actual",
      {
        type: "candidate-pair",
        localCandidateId: "host",
        remoteCandidateId: "turn",
        currentRoundTripTime: 0.025,
      },
    ],
    ["host", { type: "local-candidate", candidateType: "host" }],
    ["turn", { type: "remote-candidate", candidateType: "relay" }],
    [
      "v",
      {
        id: "v",
        type: "inbound-rtp",
        kind: "video",
        transportId: "transport",
        bytesReceived: 3000,
        timestamp: 2000,
        framesDecoded: 20,
      },
    ],
  ]);
  const res = readMetrics(stats, {
    id: "v",
    timestamp: 1000,
    bytesReceived: 1000,
    framesDecoded: 14,
  });
  assert.equal(res.mode, "relay");
  assert.equal(res.bps, 16000);
  assert.equal(res.fps, 6);
  assert.equal(res.rtt, 25);
  stats.get("turn").candidateType = "host";
  assert.equal(readMetrics(stats).path, "直连 · 网络范围待确认");
  assert.equal(readMetrics(stats, null, "wan").path, "公网直连（已确认）");
  stats.delete("turn");
  assert.equal(readMetrics(stats).mode, null);
});
test("streaming SHA-256 matches independent OpenSSL implementation across padding and chunk boundaries", () => {
  for (const n of [0, 1, 55, 56, 63, 64, 65, 128, 16384, 75013]) {
    const b = Buffer.alloc(n);
    for (let i = 0; i < n; i++) b[i] = i % 251;
    for (const block of [1, 63, 2048, 16384]) {
      const hash = new Sha256();
      for (let i = 0; i < b.length; i += block)
        hash.update(b.subarray(i, i + block));
      assert.equal(hash.hex(), createHash("sha256").update(b).digest("hex"));
    }
  }
  assert.equal(validName("../private"), false);
  assert.equal(validName("hello\\bad"), false);
  assert.equal(validName(".."), false);
  assert.equal(validName("照片 12.jpg"), true);
});
function fakeFiles() {
  const wire = [],
    statuses = [],
    saves = [];
  const ch = {
    readyState: "open",
    bufferedAmount: 0,
    send: (v) => wire.push(v),
  };
  const transfer = new FileTransfer(ch, {
    busy() {},
    status: (v) => statuses.push(v),
    list() {},
    save: (...a) => saves.push(a),
    inputBusy: () => false,
    relay: () => false,
  });
  return { wire, transfer, statuses, saves };
}
test("bad download signature cannot release a save link; cancellation clears state", async () => {
  const { transfer, wire, saves } = fakeFiles();
  transfer.get("测试.txt");
  await transfer.receive(
    JSON.stringify({ type: "begin", name: "测试.txt", size: 3 }),
  );
  await transfer.receive(Uint8Array.from([1, 2, 3]).buffer);
  await assert.rejects(
    transfer.receive(
      JSON.stringify({ type: "finish", sha256: "0".repeat(64) }),
    ),
    /校验/,
  );
  transfer.abort("校验失败");
  assert.deepEqual(
    wire.map((v) => JSON.parse(v).type),
    ["get", "cancel"],
  );
  assert.deepEqual(saves, []);
  assert.equal(transfer.task, null);
  transfer.dispose();
});
test("4 Mbit deployment profiles adapt to a stable drag or sustained network pressure", () => {
  const high = { longEdge: 1920, fps: 30, bitrate: 5000000 };
  assert.deepEqual(effectiveQuality("direct", null), {
    longEdge: 800,
    fps: 15,
    bitrate: 700000,
  });
  assert.deepEqual(effectiveQuality("relay", null), {
    longEdge: 800,
    fps: 12,
    bitrate: 600000,
  });
  assert.deepEqual(effectiveQuality("relay", high), {
    longEdge: 800,
    fps: 12,
    bitrate: 800000,
  });
  assert.deepEqual(effectiveQuality("relay", null, "normal", true), {
    longEdge: 800,
    fps: 15,
    bitrate: 1000000,
  });
  assert.deepEqual(effectiveQuality("relay", high, "normal", true), {
    longEdge: 800,
    fps: 15,
    bitrate: 1200000,
  });
  assert.deepEqual(effectiveQuality("relay", high, "weak"), {
    longEdge: 640,
    fps: 8,
    bitrate: 350000,
  });
  assert.deepEqual(effectiveQuality("relay", high, "weaker"), {
    longEdge: 640,
    fps: 6,
    bitrate: 220000,
  });
  assert.deepEqual(effectiveQuality("relay", high, "poor"), {
    longEdge: 640,
    fps: 4,
    bitrate: 150000,
  });
  assert.deepEqual(effectiveQuality("direct", high), high);
  assert.equal(fileBudget("direct", 700000, 450000), Infinity);
  assert.equal(fileBudget("relay", 600000, 1000000), 2080000);
  assert.equal(fileBudget("relay", 600000, 500000), 2480000);
  assert.equal(fileBudget("relay", 600000, 500000, "weak"), 0);
  const g = new GestureMotion();
  g.start(1, { x: 0, y: 0 }, 1);
  for (let i = 1; i <= 3; i++) g.move(1, { x: i / 10, y: 0 }, i * 100);
  assert.equal(g.until, 0);
  g.move(1, { x: 0.4, y: 0 }, 500);
  assert.equal(g.until, 2100);
  g.end(1);
  g.move(1, { x: 0.6, y: 0 }, 700);
  assert.equal(g.until, 2100);
});
test("verified download and empty upload complete via the data channel", async () => {
  const { transfer, wire, saves } = fakeFiles(),
    bytes = Buffer.from("汉字 / hello");
  const digest = createHash("sha256").update(bytes).digest("hex");
  transfer.get("file.txt");
  await transfer.receive(
    JSON.stringify({ type: "begin", name: "file.txt", size: bytes.length }),
  );
  await transfer.receive(new Uint8Array(bytes).buffer);
  await transfer.receive(JSON.stringify({ type: "finish", sha256: digest }));
  assert.equal(JSON.parse(wire.at(-1)).sha256, digest);
  assert.match(saves.at(-1)[0], /^blob:/);
  const f = new File([], "empty.txt");
  transfer.upload(f);
  await transfer.receive('{"type":"ready"}');
  const finish = JSON.parse(wire.at(-1));
  assert.equal(finish.type, "finish");
  await transfer.receive(JSON.stringify({ ...finish, type: "done" }));
  assert.equal(JSON.parse(wire.at(-1)).type, "list");
  transfer.dispose();
});

class FakePC {
  constructor() {
    this.signalingState = "stable";
    this.iceConnectionState = "new";
    this.seen = [];
  }
  addTransceiver() {}
  createDataChannel() {
    return { readyState: "connecting", close() {} };
  }
  async createOffer(opts) {
    return { type: "offer", sdp: opts.iceRestart ? "restart" : "first" };
  }
  async setLocalDescription() {
    this.signalingState = "have-local-offer";
  }
  async setRemoteDescription(desc) {
    this.remoteDescription = desc;
    this.signalingState = "stable";
  }
  async addIceCandidate(c) {
    this.seen.push(c);
  }
  setConfiguration(opts) {
    this.opts = opts;
  }
  close() {}
}
test("fallback starts only after ready, requests at most one credential set, never in direct-only", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const messages = [],
    errors = [];
  const cb = { fail: (m) => errors.push(m), status() {} };
  const s = new PeerSession(
    { sessionId: "1", directOnly: false, iceServers: [] },
    (m) => messages.push(m),
    cb,
  );
  s.fallback();
  assert.equal(messages.length, 0);
  await s.start();
  await s.addCandidate({ candidate: "candidate:1" });
  assert.equal(s.pending.length, 1);
  s.fallback();
  assert.equal(messages.at(-1).type, "relay");
  const servers = [{ urls: "turn:example.test" }];
  await s.allowRelay(servers);
  assert.equal(s.pc.opts, undefined);
  await s.answer("answer");
  assert.equal(s.pc.opts.iceServers, servers);
  assert.equal(s.pc.seen.length, 1);
  assert.equal(messages.at(-1).sdp, "restart");
  s.close();
  const direct = new PeerSession(
    { sessionId: "2", directOnly: true },
    (m) => messages.push(m),
    cb,
  );
  await direct.start();
  direct.fallback();
  assert.match(errors.at(-1), /仅直连/);
  assert.equal(messages.at(-1).type, "offer");
  direct.close();
  delete globalThis.RTCPeerConnection;
});
test("an active relay refreshes expiry-bound credentials and stops renewal after direct recovery", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const messages = [],
    s = new PeerSession(
      { sessionId: "renew", directOnly: false },
      (m) => messages.push(m),
      { status() {}, fail() {} },
    );
  await s.start();
  await s.answer("one");
  s.fallback();
  const expires = Math.floor(Date.now() / 1000) + 3600;
  await s.allowRelay([
    {
      urls: "turn:example.test",
      username: expires + ":opaque",
      credential: "test-fixture",
    },
  ]);
  await s.answer("two");
  s.pc.iceConnectionState = "connected";
  s.observePath("relay");
  assert.equal(s.renewAt, expires * 1000 - 300000);
  assert.ok(s.renewTimer);
  s.renewRelay();
  assert.equal(messages.at(-1).type, "relay");
  await s.allowRelay([
    {
      urls: "turn:example.test",
      username: expires + 3300 + ":opaque",
      credential: "new-fixture",
    },
  ]);
  assert.equal(messages.at(-1).sdp, "restart");
  assert.equal(s.pc.opts.iceServers[0].credential, "new-fixture");
  s.observePath("direct");
  assert.equal(s.renewTimer, null);
  const n = messages.length;
  s.renewRelay();
  assert.equal(messages.length, n);
  s.close();
  delete globalThis.RTCPeerConnection;
});
test("short code entry preserves leading zeros, old invites and unambiguous device identity", () => {
  assert.deepEqual(parsePairCode("００１２-３４ ５６"), {
    code: "00123456",
    format: "short",
  });
  assert.deepEqual(parsePairCode("abcde-fghij-klm"), {
    code: "ABCDEFGHIJKLM",
    format: "legacy",
  });
  assert.equal(parsePairCode("12345"), null);
  assert.equal(parsePairCode("abcd/1234"), null);
  const a = { id: "a", online: true },
    b = { id: "b", online: true },
    c = { id: "c", online: false };
  assert.equal(pairedTarget({ deviceId: "a" }, [b, a], new Set(["b", "a"])), a);
  assert.equal(pairedTarget({ ok: true }, [a, b], new Set(["b"])), a);
  assert.equal(pairedTarget({ ok: true }, [a, b, c], new Set(["b"])), null);
  assert.equal(pairedTarget({ deviceId: "c" }, [a, c], new Set(["a"])), c);
});
