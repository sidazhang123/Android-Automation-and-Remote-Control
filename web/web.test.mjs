import { activityResults, canStartAutomation } from "./automation.mjs";
import { mergeResults } from "./activity-log.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { applicationKey, iosHomeScreenHint } from "./wake-push.mjs";
import {DirectCheck, addressClass} from "./direct-check.mjs";

// 配对浏览器只有在设备状态已确认且手机允许自动化时才允许发起运行。
test("automation start follows device availability and the phone switch",()=>{
  for(const availability of ["connectable","wakeable","offline","unknown"]){
    const device={availability};
    assert.equal(canStartAutomation(device,true,false),["connectable","wakeable"].includes(availability));
    assert.equal(canStartAutomation(device,false,false),false);
    assert.equal(canStartAutomation(device,true,true),false);
  }
  assert.equal(canStartAutomation(undefined,true,false),false);
});

// 所有终态均可查阅，排队和进度不写结果。保留文字原意，缺少启动时间时不显示虚构耗时。
test("activity summaries include only terminal runs, normalized text and measured duration", () => {
  const runs = ["queued","running","success","failed","cancelled","skipped","interrupted"].map((state,i) => ({
    runId: "run"+i, state, moduleId:"check", source:"boot", at:76000,
    startAt:state==="skipped"?0:10000, text:"  第一步\n\t完成   "
  }));
  const snapshot = {modules:[{id:"check",name:"画面检查"}], runs};
  const rows = activityResults({id:"phone",name:"备用机"},snapshot);
  assert.deepEqual(rows.map(r=>r.status),["已完成","失败","已停止","已跳过","已中断"]);
  assert.equal(rows[0].message,"第一步 完成");
  assert.equal(rows[0].title,"画面检查");
  assert.equal(rows[0].meta,"备用机 · 开机 · 耗时 1 分 6 秒");
  assert.equal(rows[3].meta,"备用机 · 开机");
  const long = activityResults({id:"phone"},{runs:[{...runs[2],text:"💡".repeat(100)}]});
  assert.equal(long[0].message,"💡".repeat(90)+"…");
  assert.equal(long[0].title,"check");
});

// 同文案、同运行编号在不同设备上仍是两条活动，撤销或过期只影响该设备。
test("activity combines matching run IDs across devices, backfill, updates and expiry", () => {
  const a={runId:"shared", at:10, message:"完成"};
  const b={...a,runId:"late",at:5};
  let rows=mergeResults([{message:"已连接",at:8}],"A",[a,a]);
  rows=mergeResults(rows,"B",[a]);
  rows=mergeResults(rows,"A",[a,b]);
  assert.deepEqual(rows.map(r=>r.at),[5,8,10,10]);
  assert.deepEqual(rows.map(r=>r.deviceId),["A",undefined,"A","B"]);
  rows=mergeResults(rows,"A",[{...a,message:"补报"}]);
  assert.deepEqual(rows.map(r=>r.message),["已连接","补报","完成"]);
  assert.deepEqual(mergeResults(rows,"B",[]).map(r=>r.message),["已连接","补报"]);
  const many=Array.from({length:120},(_,index)=>({runId:String(index),at:index+100}));
  const bounded=mergeResults(rows,"C",many.reverse());
  assert.equal(bounded.length,100);
  assert.equal(bounded[0].at,120);
  assert.equal(bounded.at(-1).at,219);
});

// 验证 PushManager 只接收完整 P-256 公钥，错误配置不触发订阅。
test("wake push decodes the configured uncompressed VAPID key", () => {
  const bytes = Buffer.alloc(65, 253);
  bytes[0] = 4;
  assert.deepEqual(applicationKey(bytes.toString("base64url")), new Uint8Array(bytes));
  assert.throws(() => applicationKey("invalid"), /通知/);
  bytes[0] = 0;
  assert.throws(() => applicationKey(bytes.toString("base64url")), /密钥无效/);
});

// iOS 普通标签页提示安装，主屏幕和 Android 浏览器走各自原生的订阅流程。
test("iPhone Chrome and desktop-mode iPad show installation help only outside the home screen", () => {
  const phone = {userAgent:"Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) CriOS/128",platform:"iPhone",maxTouchPoints:5};
  const ipad = {userAgent:"Mozilla/5.0 (Macintosh)",platform:"MacIntel",maxTouchPoints:5};
  const android = {userAgent:"Mozilla/5.0 (Linux; Android 13)",platform:"Linux",maxTouchPoints:5};
  assert.equal(iosHomeScreenHint(phone, false), true);
  assert.equal(iosHomeScreenHint(ipad, false), true);
  assert.equal(iosHomeScreenHint(phone, true), false);
  assert.equal(iosHomeScreenHint(android, false), false);
});

// 无页面时的推送必须显示通用通知，点击只回到受保护的入口，页面自行检查设备。
test("closed-page readiness push returns to its own console and never starts control", async () => {
  const scope = "https://controller.example/new_rc/";
  const calls = [];
  const listeners = new Map();
  let windows = [];
  const self = {
    addEventListener: (name, fn) => listeners.set(name, fn),
    registration: {scope, showNotification: async (title, data) => calls.push([title, data.tag])},
    clients: {matchAll: async () => windows, openWindow: async url => calls.push(url)},
  };
  runInNewContext(readFileSync(new URL("./wake-worker.js", import.meta.url), "utf8"), {self, URL});
  function dispatch(name) {
    let complete;
    listeners.get(name)({notification: {close() {}}, waitUntil: work => {complete = work;}});
    return complete;
  }
  await dispatch("push");
  assert.deepEqual(calls.pop(), ["登记唤醒的设备已上线", "remote-wake-ready"]);
  windows = [{url: "https://controller.example/another/"}];
  await dispatch("notificationclick");
  assert.equal(calls.pop(), scope);
  windows = [{url: scope, focus: async () => calls.push("focused"), postMessage: message => calls.push(message.type)}];
  await dispatch("notificationclick");
  assert.deepEqual(calls, ["refresh-wake-devices", "focused"]);
});
import {
  PeerSession,
  VideoRecovery,
  videoPoint,
  readMetrics,
  effectiveQuality,
  LinkQuality,
  GestureMotion,
} from "./rtc.mjs";

test("missing first picture requests bounded keyframes, then a capture rebind, then reconnect", () => {
  const recovery = new VideoRecovery();
  for (const [time, action] of [
    [0,"refresh"], [1000,null], [2000,"refresh"], [5999,null],
    [6000,"rebind"], [13999,null], [14000,"restart"], [20000,null],
  ]) assert.equal(recovery.next(time), action);
  assert.equal(recovery.lowUntil, 0);
  recovery.presented();
  assert.equal(recovery.next(80000), null);
});

test("screen remaining static after presentation never forces refresh or a quality change", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  for (let t=0; t<120000; t+=2000) {
    recovery.observeSender(20,18,t);
    recovery.observeInbound({id:"v",framesDecoded:17,packetsReceived:73},t);
    assert.equal(recovery.next(t), null);
  }
  assert.equal(recovery.lowUntil,0);
});

test("stall despite unchanged packet loss: sender changes and intended input survive bounded backoff", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(1,1,0);
  recovery.observeSender(2,2,1000);
  recovery.expect(2300);
  assert.equal(recovery.next(3200),"refresh");
  assert.ok(recovery.lowUntil > 3200);
  recovery.presented();
  assert.equal(recovery.next(6000),null);
  recovery.expect(7000); // another action, with an unresponsive capturer
  assert.equal(recovery.next(9199),null);
  assert.equal(recovery.next(9200),"refresh");
  recovery.suspend();
  assert.equal(recovery.next(30000),null);
});

test("decoder advancing without presentation is distinct from silence or an SSRC switch", () => {
  const recovery=new VideoRecovery();
  recovery.presented();
  const sample=(id,n,t)=>recovery.observeInbound({id,framesDecoded:n,packetsReceived:n*2},t);
  sample("a",2,0);
  sample("b",30,1000);
  assert.equal(recovery.next(4000),null);
  sample("b",31,4100);
  assert.equal(recovery.decodingWithoutRender,true);
  assert.equal(recovery.next(6400),"refresh");
  recovery.presented();
  assert.equal(recovery.decodingWithoutRender,false);
  assert.equal(recovery.next(20000),null);
});

test("an input followed by re-encoded frames of source 439 gets one mirror rebind", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(439, 302, 0);
  recovery.input(100);
  assert.equal(recovery.next(2300), "refresh");
  recovery.observeInbound({id: "video", framesDecoded: 301, packetsReceived: 400}, 2400);
  recovery.observeSender(439, 303, 2500);
  assert.equal(recovery.presented(), false);
  recovery.observeInbound({id: "video", framesDecoded: 302, packetsReceived: 405}, 3300);
  assert.equal(recovery.presented(), false);
  assert.equal(recovery.next(4300), "rebind");
  // Even a tap that produces no change gets at most one rebind per revision.
  recovery.observeSender(439, 304, 4500);
  assert.equal(recovery.presented(), true);
  recovery.input(4900);
  assert.equal(recovery.presented(), true);
  for (let t = 6000; t < 60000; t += 2000) {
    recovery.observeSender(439, 304, t);
    assert.equal(recovery.next(t), null);
  }
});

test("fresh source plus a presented frame resolves input; legacy and hidden sessions need no deep probe", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(439, 302, 0);
  recovery.input(100);
  assert.equal(recovery.next(2300), "refresh");
  recovery.presented();
  assert.equal(recovery.observeSender(440, 303, 2450), true);
  assert.equal(recovery.next(10000), null);
  recovery.input(11000); // health information expired
  assert.equal(recovery.presented(), true);
  recovery.observeSender(440, 304, 12000);
  recovery.input(12001);
  recovery.suspend();
  assert.equal(recovery.next(35000), null);
  const legacy = new VideoRecovery();
  legacy.presented();
  legacy.input(100);
  assert.equal(legacy.next(2300), "refresh");
  assert.equal(legacy.presented(), true);
  assert.equal(legacy.next(10000), null);
});

test("a source sample that arrives before a frozen input's first refresh cannot validate its repeated frame", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(435, 299, 0);
  recovery.input(150);
  recovery.observeSender(439, 302, 1950); // caught up with pre-input display activity
  assert.equal(recovery.next(2350), "refresh");
  assert.equal(recovery.presented(), false);
  recovery.observeSender(439, 303, 3900);
  assert.equal(recovery.next(4350), "rebind");
  recovery.observeSender(440, 304, 4600);
  assert.equal(recovery.presented(), true);
  assert.equal(recovery.next(20000), null);
});

test("an earlier presentation cannot hide a lost burst ending on a static frame", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(1, 1, 0);
  recovery.presented(); // the pre-loss frame arrived between health samples
  recovery.observeSender(14, 14, 2000);
  assert.equal(recovery.next(2000), null);
  recovery.presented(); // one delayed frame still leaves the final frame missing
  recovery.observeSender(14, 14, 4000);
  assert.equal(recovery.next(6200), "refresh");
  recovery.presented(); // refreshed latest screen
  recovery.observeSender(14, 14, 7000);
  recovery.observeSender(14, 15, 9000); // delayed counter for the refresh itself
  recovery.observeSender(14, 15, 11000);
  assert.equal(recovery.next(30000), null);
});

test("late frames that catch up before the sender settles need no tail refresh", () => {
  const recovery = new VideoRecovery();
  recovery.presented();
  recovery.observeSender(4, 4, 0);
  recovery.presented();
  recovery.observeSender(8, 8, 2000);
  for (let i = 0; i < 3; i++) recovery.presented();
  recovery.observeSender(8, 8, 4000);
  assert.equal(recovery.next(10000), null);
});
import { Sha256, FileTransfer, validName } from "./files.mjs";
import { parsePairCode, pairedTarget, deviceAvailability, deviceReport } from "./pairing.mjs";

// 配对设备待机或刚上线时显示带时刻的电量，旧设备与缺失读数沿用原说明。
test("battery belongs to a particular device report, including zero and full charge", () => {
  const sample = {availability:"wakeable",standbySeenAt:1234,batteryAt:1234,batteryPercent:0};
  const report = fields => deviceReport({...sample, ...fields}, date => String(date.getTime()));
  assert.equal(report({}), "最近待机报告 1234000 · 电量 0%。");
  assert.equal(report({batteryPercent:100}), "最近待机报告 1234000 · 电量 100%。");
  assert.equal(report({availability:"connectable",standbySeenAt:undefined,batteryPercent:61}),
    "手机已连上协调服务。最近报告 1234000 · 电量 61%。");
  for (const batteryPercent of [null,undefined,NaN,-1,101,0.5,"77"]) {
    assert.equal(report({batteryPercent}), "最近待机报告 1234000。");
  }
  for (const batteryAt of [undefined,0,1233,Number.MAX_SAFE_INTEGER]) {
    assert.equal(report({batteryAt}), "最近待机报告 1234000。");
  }
  assert.doesNotMatch(report({availability:"offline"}), /电量/);
  assert.equal(report({availability:"connectable",batteryAt:0}), "手机已连上协调服务。");
});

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
        jitterBufferEmittedCount: 20,
        jitterBufferDelay: 2.5,
        packetsReceived: 110,
        packetsLost: 10,
      },
    ],
  ]);
  const res = readMetrics(stats, {
    id: "v",
    timestamp: 1000,
    bytesReceived: 1000,
    framesDecoded: 14,
    jitterBufferEmittedCount: 14,
    jitterBufferDelay: 1,
    packetsReceived: 91,
    packetsLost: 9,
  });
  assert.equal(res.mode, "relay");
  assert.equal(res.bps, 16000);
  assert.equal(res.fps, 6);
  assert.equal(res.rtt, 25);
  assert.equal(res.bufferMs, 250);
  assert.equal(res.loss, 0.05);
  assert.equal(readMetrics(stats, res.video).bufferMs, null);
  assert.equal(readMetrics(stats, { ...res.video, id: "new" }).loss, null);
  stats.get("turn").candidateType = "host";
  assert.equal(readMetrics(stats).path, "直连");
  stats.get("host").address = "192.168.2.12";
  stats.get("turn").address = "192.168.2.13";
  assert.equal(readMetrics(stats).path, "IPv4 直连");
  stats.get("host").address = "2606::1";
  stats.get("turn").address = "240e::2";
  assert.equal(readMetrics(stats).path, "IPv6 直连");
  stats.get("turn").address = "masked.local";
  assert.equal(readMetrics(stats).path, "直连");
  stats.get("host").address = "fe80::1";
  stats.get("turn").address = "fe80::2";
  assert.equal(readMetrics(stats).path, "局域网直连（链路本地地址）");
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
    paused: () => false,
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
test("normal relay respects manual settings, with shared protection under congestion", () => {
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
  assert.deepEqual(effectiveQuality("relay", high), high);
  assert.deepEqual(effectiveQuality("relay", null, "normal", true), {
    longEdge: 800,
    fps: 15,
    bitrate: 1000000,
  });
  assert.deepEqual(effectiveQuality("relay", high, "normal", true), high);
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
test("queue growth pauses files first, and new ICE paths learn a fresh baseline", () => {
  const q = new LinkQuality();
  q.sample({ pairId: "a", rtt: 25 });
  q.sample({ pairId: "a", rtt: 145 });
  assert.equal(q.paused, true);
  assert.equal(q.grade, "normal");
  for (let i = 0; i < 10; i++) q.sample({ rtt: null, loss: null, bufferMs: null, fps: 0 });
  assert.equal(q.paused, true);
  for (let i = 0; i < 3; i++) q.sample({ pairId: "b", rtt: 180 });
  assert.equal(q.paused, false);
  assert.equal(q.grade, "normal");
  for (let i = 0; i < 3; i++) q.sample({ bufferMs: 170 });
  assert.equal(q.grade, "weak");
  assert.equal(q.paused, true);
});
test("sustained loss cuts quality quickly and restores files last", () => {
  const q = new LinkQuality();
  for (let i = 0; i < 3; i++) q.sample({ loss: 0.09 });
  assert.equal(q.grade, "weaker");
  q.sample({ loss: 0.12 });
  q.sample({ loss: 0.12 });
  assert.equal(q.grade, "poor");
  for (const grade of ["weaker", "weak", "normal"]) {
    for (let i = 0; i < 5; i++) q.sample({ loss: 0 });
    assert.equal(q.grade, grade);
    assert.equal(q.paused, true);
  }
  for (let i = 0; i < 3; i++) q.sample({ loss: 0 });
  assert.equal(q.paused, false);
});
test("upload yields for input and congestion, resumes on drain without a rate budget", async () => {
  const {transfer, wire} = fakeFiles();
  const events = new EventTarget();
  transfer.ch.addEventListener = events.addEventListener.bind(events);
  transfer.ch.removeEventListener = events.removeEventListener.bind(events);
  transfer.ch.bufferedAmount = 70 * 1024;
  let paused = true, busy = true;
  transfer.ui.paused = () => paused;
  transfer.ui.inputBusy = () => busy;
  const blob = new Blob([new Uint8Array(17000)]);
  const t = transfer.begin("put", "new.bin");
  t.file = blob;
  t.size = blob.size;
  const sending = transfer.sendChunks(t);
  assert.equal(wire.length, 0);
  paused = false;
  await new Promise((r) => setTimeout(r, 70));
  assert.equal(wire.length, 0);
  busy = false;
  await new Promise((r) => setTimeout(r, 70));
  assert.equal(wire.length, 0);
  transfer.ch.bufferedAmount = 0;
  events.dispatchEvent(new Event("bufferedamountlow"));
  await sending;
  assert.deepEqual(wire.slice(0, 2).map((b) => b.length), [16384, 616]);
  assert.equal(JSON.parse(wire[2]).type, "finish");
  transfer.dispose();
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
  constructor(config) {
    this.initialConfig = config;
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
// 新中继首轮允许并行申请候选；短暂 ICE 异常或切网不会重开 offer 或重置总期限。
test("gated relay prewarms TURN, offers once immediately, and leaves a fast ICE failure to the click deadline", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const signals=[], failures=[], recovery=[], status=[];
  const session={sessionId:"gate",relayOnly:true,relayGate:true,relayDiagnostics:true,
    iceServers:[{urls:["turns:relay.example:443?transport=tcp"]}]};
  const peer=new PeerSession(session, m=>signals.push(m), {
    fail:m=>failures.push(m), recover:()=>recovery.push(true), status:m=>status.push(m),
  });
  try {
    assert.equal(peer.pc.initialConfig.iceCandidatePoolSize,1);
    assert.equal(peer.pc.initialConfig.iceTransportPolicy,"relay");
    await peer.start();
    await peer.start();
    assert.equal(signals.filter(m=>m.type==="offer").length,1);
    assert.equal(peer.timer,undefined);
    peer.pc.iceConnectionState="failed";
    peer.iceChanged();
    peer.pc.iceConnectionState="disconnected";
    peer.iceChanged();
    await peer.restartForNetworkChange();
    assert.deepEqual(failures,[]);
    assert.deepEqual(recovery,[]);
    assert.deepEqual(signals.filter(m=>m.stage==="web-start-issue").map(m=>m.value),[1]);
    assert.equal(signals.filter(m=>m.type==="offer").length,1);
    assert.equal(peer.timer,undefined);
    peer.pc.iceConnectionState="connected";
    peer.iceChanged();
    assert.match(status.at(-1),/中继已连通/);
  } finally {peer.close();delete globalThis.RTCPeerConnection;}
});

// iOS 若不接受候选池配置，立即走无池中继 offer；不降低 relay-only 传输限制。
test("gated relay can gather on offer on implementations rejecting candidate pools", async () => {
  class Legacy extends FakePC {
    constructor(config) {if (config.iceCandidatePoolSize) throw new TypeError("pool unsupported"); super(config);}
  }
  globalThis.RTCPeerConnection=Legacy;
  const signal=[];
  let p;
  try {
    p=new PeerSession({sessionId:"gate",relayOnly:true,relayGate:true,iceServers:[{urls:"turns:test"}]},m=>signal.push(m),{});
    assert.equal(p.pc.initialConfig.iceTransportPolicy,"relay");
    await p.start();
    assert.equal(signal[0].type,"offer");
    assert.equal(p.timer,undefined);
  } finally {p?.close();delete globalThis.RTCPeerConnection;}
});
// 覆盖首轮就被关闭的中继会话。缺失统计、实测零和双向正计数分别保留。
test("relay diagnostics retain bounded startup evidence before failure and keep private candidate material out", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const messages = [], failures = [];
  const turn = {urls:"turns:private.example", username:"private-user", credential:"private-password"};
  const s = new PeerSession({sessionId:"test",relayOnly:true,relayDiagnostics:true,iceServers:[turn]},
    m => messages.push(m), {fail:m=>failures.push(m), status(){}, controlOpen(){}});
  const diagnostics = () => messages.filter(m => m.type === "relay-diag");
  const values = stage => diagnostics().filter(m => m.stage === stage).map(m => m.value);
  const candidate = "candidate:private-foundation 1 UDP 3 198.51.100.7 2345 typ relay";
  try {
    s.pc.getStats = async () => new Map();
    s.pc.createOffer = async () => ({type:"offer",sdp:"v=0\r\na="+candidate+"\r\n"});
    await s.start();
    assert.deepEqual(values("pair-stats"),[0]);
    await s.addCandidate({candidate});
    await s.answer("v=0\r\na="+candidate+"\r\n");
    s.pc.onicecandidate({candidate:{candidate}});
    assert.deepEqual(values("local-relay"),[1]);
    assert.deepEqual(values("remote-relay"),[1]);
    s.pc.iceGatheringState="complete";
    s.pc.onicecandidate({candidate:null});
    s.pc.onicegatheringstatechange();
    s.pc.onicecandidateerror({errorCode:701,url:"turns:secret",errorText:"private-address"});
    s.pc.iceConnectionState="checking";
    s.iceChanged();
    const sample = new Map([["hidden",{type:"candidate-pair",requestsSent:0,requestsReceived:0}]]);
    s.observeRelayStats(sample);
    sample.get("hidden").requestsSent=4;
    sample.get("hidden").responsesReceived=1;
    s.observeRelayStats(sample);
    sample.get("hidden").requestsSent=28;
    s.observeRelayStats(sample);
    assert.deepEqual(values("check-sent"),[0,4]);
    s.pc.iceConnectionState="failed";
    s.iceChanged();
    assert.deepEqual(values("check-sent"),[0,4,28]);
    assert.deepEqual(values("check-received"),[0]);
    assert.deepEqual(values("response-received"),[1]);
    assert.deepEqual(values("response-sent"),[]);
    assert.deepEqual(values("pair-stats"),[0,1]);
    for (const stage of ["gather-done","ice-checking","ice-failed"]) assert.deepEqual(values(stage),[1]);
    assert.deepEqual(values("candidate-error"),[701]);
    assert.match(failures[0],/中继连接超时/);
    for (const row of diagnostics()) {
      assert.deepEqual(Object.keys(row).sort(),["sessionId","stage","type","value"]);
      assert.ok(Number.isInteger(row.value) && row.value >= 0 && row.value <= 65535);
    }
    assert.doesNotMatch(JSON.stringify(diagnostics()),/private-|198\.51|turns:|2345/);
    s.close();
    const count = diagnostics().length;
    s.pc.onicecandidateerror({errorCode:500});
    await Promise.resolve();
    assert.equal(diagnostics().length,count);
  } finally {s.close();delete globalThis.RTCPeerConnection;}
});

// 自动回退只归入含 relay 的候选对；不支持诊断的协调器继续沿用旧协议。
test("mixed direct/relay stats report only attributable pairs, and older signaling servers receive no diagnostics", () => {
  globalThis.RTCPeerConnection = FakePC;
  const stats = new Map([
    ["a",{type:"local-candidate",candidateType:"relay"}],
    ["direct",{type:"candidate-pair",requestsSent:972,state:"succeeded"}],
    ["relay",{type:"candidate-pair",localCandidateId:"a",requestsSent:0,responsesSent:80000,state:"in-progress"}],
  ]);
  try {
    for (const supported of [true,false]) {
      const sent = [], s = new PeerSession({sessionId:"test",relayDiagnostics:supported},
        message=>sent.push(message), {status(){},controlOpen(){}});
      try {
        s.observeRelayStats(stats);
        assert.equal(sent.length,0);
        s.relaySupplied=true;
        s.observeRelayStats(stats);
        stats.get("relay").state = "succeeded";
        s.observeRelayStats(stats);
        s.pc.iceConnectionState="connected";
        s.iceChanged();
        s.control.onopen();
        s.relayEvent("first-frame");
        const data = Object.fromEntries(sent.map(m=>[m.stage,m.value]));
        assert.deepEqual(data,supported ? {"local-relay":1,"pair-stats":1,"check-sent":0,
          "response-sent":65535,"pair-succeeded":1,"ice-connected":1,"control-open":1,"first-frame":1} : {});
      } finally {s.close();}
    }
  } finally {delete globalThis.RTCPeerConnection;}
});
test("direct diagnostics group signaled categories, keep selected transport and redact SDP addresses", () => {
  const report = new DirectCheck();
  const udp = "candidate:123 1 udp 80 240e::42 41000 typ host";
  const tcp = "candidate:124 1 tcp 70 hidden.local 9 typ host tcptype active";
  report.sdp("local", "v=0\r\na=" + udp + "\r\na=" + tcp + "\r\n");
  report.candidate("local", udp);
  report.candidate("remote", "candidate:9 1 UDP 400 192.168.1.99 40000 typ host");
  assert.equal(report.signaled.local.size, 2);
  assert.equal(addressClass("fe80::42"), "IPv6 链路本地");
  const stats = new Map([
    ["t", {type:"transport",selectedCandidatePairId:"p"}],
    ["p", {id:"p",type:"candidate-pair",localCandidateId:"l",remoteCandidateId:"r",requestsSent:5,responsesReceived:2}],
    ["l", {candidateType:"host",protocol:"udp",address:"240e::42"}],
    ["r", {candidateType:"host",protocol:"udp",address:"2606::42"}],
  ]);
  report.stats(stats,"connected");
  report.stats(stats,"connected");
  report.stats(new Map(),"disconnected");
  assert.match(report.text(),/请求发出 \/ 响应收到　5 \/ 2/);
  assert.match(report.text(),/最近选中的路径　host \/ UDP \/ IPv6 全球单播段 ↔ host/);
  assert.match(report.text(),/TCP active \/ mDNS/);
  assert.doesNotMatch(report.text(),/240e|2606|hidden\.local|192\.168|41000|candidate:/);
});
test("direct checks retain per-pair families and directional counts without inferring hidden addresses", () => {
  const report = new DirectCheck();
  const remote = {protocol:"udp", candidateType:"host", address:"240e::42"};
  const local = {protocol:"udp", candidateType:"host", address:"private-mdns.local"};
  const base = {type:"candidate-pair", localCandidateId:"local", remoteCandidateId:"remote"};
  const inbound = {requestsReceived:3, responsesSent:2};
  const p = {...base, id:"pair-token-one", requestsSent:2, responsesReceived:1, ...inbound};
  const q = {...base, id:"pair-token-two", requestsSent:1};
  const r = {...base, id:"pair-token-three", localCandidateId:"missing", requestsSent:0, responsesReceived:0};
  report.stats(new Map([["remote", remote], ["local", local], [p.id,p], [q.id,q], [r.id,r]]), "checking");
  let text = report.text();
  assert.match(text, /host \/ UDP \/ mDNS（地址族隐藏） ↔ host \/ UDP \/ IPv6 全球单播段　2 对 · 3 \/ 1（仅 1\/2 对有统计） \/ 3（仅 1\/2 对有统计） \/ 2（仅 1\/2 对有统计）/);
  assert.match(text, /未知类型 \/ 未知协议 \/ 地址未知 ↔ host \/ UDP \/ IPv6 全球单播段　1 对 · 0 \/ 0 \/ 未提供 \/ 未提供/);
  // Concrete family information can arrive late. Reclassify the existing pair
  // with its stored counters, even when the remote candidate row is gone.
  const concrete = {...local, address:"2a02::19"};
  report.stats(new Map([["local", concrete], [p.id, {...p, requestsSent:6}]]), "checking");
  report.stats(new Map([["local", local], [p.id, {...base, id:p.id}]]), "checking");
  text = report.text();
  assert.match(text, /host \/ UDP \/ IPv6 全球单播段 ↔ host \/ UDP \/ IPv6 全球单播段　1 对 · 6 \/ 1 \/ 3 \/ 2/);
  assert.match(text, /连接检查　3 个候选对；请求发出 \/ 响应收到　7 \/ 1（仅 2\/3 对有统计）/);
  assert.doesNotMatch(text, /240e|2a02|private-mdns|pair-token/);
});
test("only accepted numeric remote host classes from one ICE generation can label a hidden stats address", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const report = new DirectCheck();
  const s = new PeerSession({sessionId:"1"}, () => {}, {}, report);
  const g = "testGeneration";
  const line = "candidate:147 1 UDP 140 240e::42 41000 typ host ufrag " + g;
  const embedded = "candidate:146 1 UDP 140 192.168.1.99 41000 typ host";
  const sdp = "v=0\r\na=ice-ufrag:" + g + "\r\na=" + embedded + "\r\n";
  const row = {type:"remote-candidate",candidateType:"host",protocol:"udp",priority:140,foundation:"147",usernameFragment:g};
  const local = {...row,type:"local-candidate"};
  const pair = {type:"candidate-pair",id:"pair-identifier",localCandidateId:"l",remoteCandidateId:"r",requestsSent:7};
  const sample = remote => report.stats(new Map([
    ["t",{type:"transport",selectedCandidatePairId:pair.id}], [pair.id,pair], ["r",remote], ["l",local],
  ]), "checking");
  const path = () => report.text().split("\n").find(line => line.startsWith("最近选中的路径"));
  try {
    await s.start();
    await s.addCandidate({candidate:line}); // Queued until an answer is set.
    assert.equal(report.remoteFamilies.size, 0);
    await s.answer(sdp);
    sample(row);
    assert.match(path(), /UDP \/ 地址未知 ↔ host \/ UDP \/ IPv6 全球单播段（按远端信令匹配）/);
    sample({...row,address:"240e::42"});
    assert.doesNotMatch(path(), /信令匹配/);
    // Fresh pairs with hidden addresses can also use candidates from an accepted SDP.
    const view = (overrides, label) => {
      pair.id = label;
      sample({...row,...overrides});
      return path();
    };
    assert.match(view({foundation:"146"},"sdp"),/IPv4 私网（按远端信令匹配）/);
    for (const [id, change] of Object.entries({missing:{foundation:undefined}, priority:{priority:undefined},
      wrong:{priority:5}, protocol:{protocol:"tcp"}, prflx:{candidateType:"prflx"}, stale:{usernameFragment:"old"}})) {
      assert.doesNotMatch(view(change,id),/信令匹配/);
    }
    s.pc.addIceCandidate = async () => { throw new DOMException("rejected", "OperationError"); };
    await s.addCandidate({candidate:line.replace("147 ", "151 ")});
    assert.doesNotMatch(view({foundation:"151"},"rejected"),/信令匹配/);
    s.pc.addIceCandidate = async () => {};
    await s.addCandidate({candidate:line.replace("147 ", "149 ").replace(g, "other")});
    assert.doesNotMatch(view({foundation:"149"},"wrongGeneration"),/信令匹配/);
    view({},"lateCollision");
    await s.addCandidate({candidate:line.replace("240e::42","hidden.local")});
    assert.doesNotMatch(path(),/信令匹配/); // Revoked even after the last stats poll.
    await s.addCandidate({candidate:line});
    assert.doesNotMatch(path(),/信令匹配/);
    assert.match(view({foundation:"146"},"preRestart"),/信令匹配/);
    report.acceptedAnswer(sdp.replace(g,"next"));
    assert.doesNotMatch(path(),/信令匹配/);
    assert.doesNotMatch(report.text(),/240e::42|192\.168|hidden\.local|testGeneration|pair-identifier|41000/);
    for (const invalid of [sdp.replace("a=ice-ufrag:" + g, ""), sdp + "a=ice-ufrag:second\r\n"]) {
      const other = new DirectCheck();
      other.acceptedAnswer(invalid);
      other.acceptedRemote(line);
      assert.equal(other.remoteFamilies.size, 0);
    }
  } finally {s.close();delete globalThis.RTCPeerConnection;}
});
test("opt-in Cloudflare gathering attributes a numeric mapping only to an exact local STUN URL", () => {
  globalThis.RTCPeerConnection = FakePC;
  const report = new DirectCheck();
  const s = new PeerSession({sessionId:"1"}, () => {}, {}, report);
  const url = "stun:stun.cloudflare.com:3478";
  const c = {url, type:"srflx", candidate:"candidate:52 1 UDP 400 2606::52 41000 typ srflx"};
  const emit = candidate => s.pc.onicecandidate({candidate});
  try {
    emit(c);
    assert.doesNotMatch(report.text(),/Cloudflare/);
    report.cloudflareProbe = true;
    for (const source of [undefined, "", "stun:example.test:3478", url + "0", url + "/"])
      emit({...c,url:source});
    emit({...c,type:"host",candidate:c.candidate.replace("srflx","host")});
    emit({...c,candidate:c.candidate.replace("2606::52","only.local")});
    const stat = {type:"local-candidate",candidateType:"srflx",url,address:"2606::52"};
    report.stats(new Map([["remote",{...stat,type:"remote-candidate"}],["hidden",{...stat,address:null}],
      ["unattributed",{...stat,url:undefined}]]), "checking");
    assert.match(report.text(), /Cloudflare STUN 映射　未观察到/);
    report.stats(new Map([["v6",stat]]), "checking");
    assert.match(report.text(), /Cloudflare STUN 映射　IPv6\n/);
    emit(c);
    emit({url:"stun:stun.cloudflare.com", address:"198.51.100.51",
      candidate:"candidate:51 1 UDP 400 198.51.100.51 41000 typ srflx"});
    assert.match(report.text(), /Cloudflare STUN 映射　IPv4、IPv6/);
    assert.doesNotMatch(report.text(), /198\.51\.100|2606::|41000|stun:|only\.local/);
  } finally {s.close();delete globalThis.RTCPeerConnection;}
});
test("only actual browser OperationErrors count as rejected trickled ICE candidates", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const report = new DirectCheck();
  const s = new PeerSession({sessionId:"1"}, () => {}, {}, report);
  try {
    const line = "candidate:42 1 UDP 1 240e::99 40010 typ host";
    const relay = "candidate:43 1 UDP 1 240e::99 40011 typ relay";
    let attempts = 0;
    s.pc.addIceCandidate = async () => {
      attempts++;
      throw new DOMException("private-error-240e::99", "OperationError");
    };
    await s.start();
    await s.addCandidate({candidate:line});
    await s.addCandidate({candidate:relay});
    assert.equal(report.rejected.size, 0);
    await s.answer("v=0\r\na=" + line);
    assert.equal(attempts, 1);
    assert.match(report.text(), /增量候选报错　host \/ UDP \/ IPv6 全球单播段 × 1/);
    s.pc.addIceCandidate = async () => {};
    await s.addCandidate({candidate:line});
    s.pc.addIceCandidate = async () => { throw new TypeError("not an ICE OperationError"); };
    await assert.rejects(s.addCandidate({candidate:line}), TypeError);
    assert.equal(report.rejected.get("host / UDP / IPv6 全球单播段"), 1);
    assert.doesNotMatch(report.text(), /private-error|240e|40010|candidate:42/);
  } finally {s.close();delete globalThis.RTCPeerConnection;}
});
test("diagnostic direct trial keeps its 40-second deadline on failed ICE and never provisions TURN", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const messages=[], errors=[];
  const s = new PeerSession({sessionId:"1",directOnly:false,iceServers:[{urls:["turn:x","stun:y"]}]},
    m=>messages.push(m), {status(){},fail:m=>errors.push(m)}, new DirectCheck());
  try {
    assert.deepEqual(s.directServers,[{urls:["stun:y"]}]);
    await s.start();
    assert.equal(s.timer._idleTimeout,40000);
    s.pc.iceConnectionState="failed";
    s.iceChanged();
    assert.equal(errors.length,0);
    await s.allowRelay([{urls:"turn:x"}]);
    s.fallback();
    assert.equal(errors.length,1);
    assert.deepEqual(messages.map(m=>m.type),["offer"]);
  } finally {s.close();delete globalThis.RTCPeerConnection;}
});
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
test("relay-only uses TURN on the first offer, network changes and credential renewal", async () => {
  globalThis.RTCPeerConnection = FakePC;
  const signals = [], errors = [];
  const expires = Math.floor(Date.now() / 1000) + 3600;
  const turn = {
    urls: ["stun:example.test", "turns:example.test:443?transport=tcp"],
    username: expires + ":test",
    credential: "fixture",
  };
  const session = new PeerSession({sessionId: "forced", relayOnly: true, iceServers: [turn]},
    m => signals.push(m), {status() {}, fail: m => errors.push(m)});
  try {
    assert.deepEqual(session.pc.initialConfig, {
      iceTransportPolicy: "relay",
      iceServers: [{...turn, urls: ["turns:example.test:443?transport=tcp"]}],
    });
    await session.start();
    assert.deepEqual(signals.map(m => [m.type, m.sdp]), [["offer", "first"]]);
    assert.equal(session.timer._idleTimeout, 15000);
    assert.equal(session.renewAt, expires * 1000 - 300000);
    await session.answer("first");
    await session.restartForNetworkChange();
    assert.equal(session.pc.opts, undefined); // The initial relay-only configuration is still in force.
    assert.equal(signals.at(-1).sdp, "restart");
    assert.equal(session.timer._idleTimeout, 15000);
    await session.answer("restart");
    session.pc.iceConnectionState = "connected";
    session.observePath("relay");
    assert.ok(session.renewTimer);
    session.renewRelay();
    assert.equal(signals.at(-1).type, "relay");
    await session.allowRelay([{...turn, username: (expires + 3300) + ":test"}]);
    assert.equal(session.pc.opts.iceTransportPolicy, "relay");
    assert.equal(session.pc.opts.iceServers[0].username, (expires + 3300) + ":test");
    assert.deepEqual(session.pc.opts.iceServers[0].urls, ["turns:example.test:443?transport=tcp"]);
    session.pc.iceConnectionState = "failed";
    const count = signals.length;
    session.fallback();
    assert.match(errors.at(-1), /中继连接超时/);
    assert.equal(signals.length, count);
    assert.throws(() => new PeerSession({sessionId:"missing", relayOnly:true, iceServers:[{urls:"stun:x"}]},
      () => {}, {}), /未提供可用中继/);
  } finally {session.close(); delete globalThis.RTCPeerConnection;}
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
  assert.equal(pairedTarget({ deviceId: "c" }, null, new Set()), null);
  assert.equal(pairedTarget({ deviceId: "c" }, [a], new Set()), null);
});

test("device availability is independent of a browser's wake registration", () => {
  for (const availability of ["connectable", "wakeable", "offline"]) {
    const device = {availability, online: availability === "connectable", wakeExpiresAt: 2000000000};
    assert.equal(deviceAvailability(device), availability);
    delete device.wakeExpiresAt;
    assert.equal(deviceAvailability(device), availability);
  }
  assert.equal(deviceAvailability({online:true}), "connectable");
  assert.equal(deviceAvailability({online:false, wakeExpiresAt:2000000000}), "offline");
  assert.equal(deviceAvailability({availability:"new-state", online:true}), "offline");
});
