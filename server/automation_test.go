// 使用隔离 SQLite、HTTP 和真实 WSS 连接验证自动化队列、授权和历史，测试不访问外部服务。
package main

import (
	"bytes"
	"encoding/json"
	"image"
	"image/jpeg"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

const syncPath = "/api/device/automation/sync"
const commandPath = "/api/automation/commands"
const viewPath = "/api/automation?deviceId="

// testBatch 创建一个声明本地模块的同步请求。事件可为空，用于单独领命令。
func testBatch(events ...message) message {
	return message{"enabled": true, "modules": []message{{"id": "local.test", "name": "测试", "description": "仅限本机"}}, "acks": []string{}, "events": events}
}

// testStart 构造具有稳定请求编号的启动命令，便于模拟浏览器重发。
func testStart(device, id string) message {
	return message{"deviceId": device, "id": id, "action": "start", "moduleId": "local.test"}
}

// automationHTTP 发送带指定身份的请求，验证 HTTP 状态并返回 JSON 供业务断言。
func (f *fixture) automationHTTP(path, token, owner string, body message, want int) message {
	f.t.Helper()
	n, data, _ := f.request(path, token, owner, body)
	if n != want {
		f.t.Fatalf("%s HTTP %d want %d (%v)", path, n, want, data["error"])
	}
	return data
}

// TestAutomationQueue 检验待机独立领取、同一请求幂等、撤回与领取互斥、停止绑定和回执去重。
func TestAutomationQueue(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	read := func() message { return f.automationHTTP(viewPath+id, "", owner, nil, 200) }
	command := func(input message, status int) message {
		return f.automationHTTP(commandPath, "", owner, input, status)
	}
	sync := func(input message) []any {
		return f.automationHTTP(syncPath, token, "", input, 200)["commands"].([]any)
	}
	check := func(revision int, want bool) {
		t.Helper()
		r := f.automationHTTP("/api/device/wake-check?standby=check&revision="+strconv.Itoa(revision), token, "", message{}, 200)
		if r["pending"] != false || r["automationPending"] != want {
			t.Fatalf("standby response %v", r)
		}
	}
	if v := read(); v["enabled"] != false || len(v["modules"].([]any)) != 0 {
		t.Fatal(v)
	}
	check(1, false)
	if c := command(testStart(id, "disabled"), 409); c["error"] != "automation_disabled" {
		t.Fatal(c)
	}
	sync(testBatch())
	if v := read(); v["enabled"] != true || len(v["modules"].([]any)) != 1 {
		t.Fatal(v)
	}
	bad := testStart(id, "unknown")
	bad["moduleId"] = "unknown"
	if c := command(bad, 409); c["error"] != "module_unknown" {
		t.Fatal(c)
	}
	start := testStart(id, "first")
	command(start, 200)
	command(start, 200)
	if q := read()["commands"].([]any); len(q) != 1 || q[0].(map[string]any)["claimed"] != false {
		t.Fatal(q)
	}
	check(2, true)
	cancel := message{"id": "cancel", "action": "cancel", "deviceId": id, "commandId": "first"}
	command(cancel, 200)
	command(cancel, 200)
	command(start, 200)
	check(3, false)
	if q := sync(testBatch()); len(q) != 0 {
		t.Fatal(q)
	}
	command(testStart(id, "second"), 200)
	bad["id"] = "second"
	if c := command(bad, 409); c["error"] != "command_conflict" {
		t.Fatal(c)
	}
	cmd := sync(testBatch())[0].(map[string]any)
	run := cmd["runId"].(string)
	if cmd["id"] != "second" || cmd["claimed"] != nil || cmd["expiresAt"].(float64)-cmd["createdAt"].(float64) != 1800000 {
		t.Fatal(cmd)
	}
	if q := read()["commands"].([]any); len(q) != 1 || q[0].(map[string]any)["claimed"] != true {
		t.Fatal(q)
	}
	check(4, true)
	cancel["id"], cancel["commandId"] = "late", "second"
	command(cancel, 409)
	command(message{"id": "stop", "action": "stop", "deviceId": id, "runId": run}, 200)
	q := sync(testBatch())
	if len(q) != 2 || q[0].(map[string]any)["runId"] != run || q[1].(map[string]any)["runId"] != run || q[1].(map[string]any)["action"] != "stop" {
		t.Fatal(q)
	}
	ack := testBatch()
	ack["acks"] = []string{"second", "stop", "unknown"}
	for i := 0; i < 2; i++ {
		if q := sync(ack); len(q) != 0 {
			t.Fatal(q)
		}
	}
	command(testStart(id, "second"), 200)
	check(5, false)
	command(testStart(id, "third"), 200)
	f.automationHTTP("/api/device/wake-check", token, "", message{"standby": "stop", "revision": 6}, 200)
	check(5, false)
	if q := sync(testBatch()); len(q) != 0 || read()["enabled"] != false {
		t.Fatal("late synchronization re-enabled stopped device")
	}
	check(7, false)
	sync(testBatch())
	command(testStart(id, "fourth"), 200)
	f.automationHTTP("/api/device/wake-check", token, "", message{"standby": "stop", "revision": 6}, 200)
	check(8, true)
	off := testBatch()
	off["enabled"] = false
	if len(sync(off)) != 0 || len(sync(testBatch())) != 0 {
		t.Fatal("disabled commands returned")
	}
	check(9, false)
}

// TestAutomationSignal 验证报告不设置上线证据，设备通知不携带任务数据，且不占用或替换正在使用的媒体会话。
func TestAutomationSignal(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	f.automationHTTP(syncPath, token, "", testBatch(), 200)
	if v := f.automationHTTP(commandPath, "", owner, testStart(id, "early"), 409); v["error"] != "device_offline" {
		t.Fatal(v)
	}
	phone, web := f.ws(token, ""), f.ws("", owner)
	gateBarrier(t, phone)
	send(t, web, message{"type": "connect", "deviceId": id})
	session := recv(t, web, "session")["sessionId"]
	recv(t, phone, "session")
	f.automationHTTP(commandPath, "", owner, testStart(id, "now"), 200)
	if notice := recv(t, phone, "automation-pending"); len(notice) != 1 {
		t.Fatal(notice)
	}
	if batch := f.automationHTTP(syncPath, token, "", testBatch(), 200); len(batch["commands"].([]any)) != 1 {
		t.Fatal(batch)
	}
	send(t, phone, message{"type": "ready", "sessionId": session})
	if r := recv(t, web, "ready"); r["sessionId"] != session {
		t.Fatal("session interrupted")
	}
	if state := f.automationHTTP("/api/devices", "", owner, nil, 200)["devices"].([]any)[0].(map[string]any); state["availability"] != "connectable" {
		t.Fatal(state)
	}
}

// TestAutomationAccess 覆盖浏览器与设备角色混用、暴露跨设备内容、来源伪造、过期及主动撤销等边界。
func TestAutomationAccess(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	_, otherToken, other := f.pair()
	f.automationHTTP(syncPath, "", owner, testBatch(), 401)
	f.automationHTTP(viewPath+id, token, "", nil, 401)
	f.automationHTTP(viewPath+id, "", other, nil, 403)
	f.automationHTTP(commandPath, "", other, testStart(id, "blocked"), 403)
	f.automationHTTP(commandPath, token, "", testStart(id, "blocked"), 401)
	f.automationHTTP("/api/device/wake-check", token, "", message{}, 200)
	f.automationHTTP(syncPath, token, "", testBatch(), 200)
	body, _ := json.Marshal(testStart(id, "bad-origin"))
	for _, origin := range []string{"", "https://other.example"} {
		req := httptest.NewRequest("POST", f.srv.URL+commandPath, bytes.NewReader(body))
		req.Header.Set("Origin", origin)
		req.AddCookie(&http.Cookie{Name: "rc_browser", Value: owner})
		w := httptest.NewRecorder()
		f.a.handler().ServeHTTP(w, req)
		if w.Code != 403 {
			t.Fatal("missing origin check", origin, w.Code)
		}
	}
	f.automationHTTP(commandPath, "", owner, testStart(id, "expire"), 200)
	if v := f.automationHTTP(syncPath, otherToken, "", testBatch(), 200); len(v["commands"].([]any)) != 0 {
		t.Fatal("wrong phone received a command")
	}
	db := f.a.store.db
	if _, err := db.Exec("UPDATE automation_commands SET expires=? WHERE device=?", time.Now().UnixMilli(), id); err != nil {
		t.Fatal(err)
	}
	if v := f.automationHTTP(syncPath, token, "", testBatch(), 200); len(v["commands"].([]any)) != 0 {
		t.Fatal("expired command")
	}
	f.automationHTTP(commandPath, "", owner, testStart(id, "revoke"), 200)
	code := f.automationHTTP("/api/device/pairing", token, "", message{}, 200)["code"]
	_, _, peer := f.request("/api/pair", "", "", message{"code": code})
	f.automationHTTP(commandPath, "", peer, testStart(id, "expire-grant"), 200)
	if _, err := db.Exec("UPDATE grants SET exp=? WHERE browser=?", time.Now().Unix(), digest(peer)); err != nil {
		t.Fatal(err)
	}
	f.automationHTTP(viewPath+id, "", peer, nil, 403)
	if q := f.automationHTTP(syncPath, token, "", testBatch(), 200)["commands"].([]any); len(q) != 1 || q[0].(map[string]any)["id"] != "revoke" {
		t.Fatal(q)
	}
	f.automationHTTP("/api/device/revoke", token, "", message{}, 200)
	f.automationHTTP(viewPath+id, "", owner, nil, 403)
	if v := f.automationHTTP(syncPath, token, "", testBatch(), 200); len(v["commands"].([]any)) != 0 {
		t.Fatal("revoked command redelivered")
	}
}

// testJPEG 生成仅供内存协议测试的有效压缩图像。
func testJPEG(t *testing.T, width int) []byte {
	t.Helper()
	var b bytes.Buffer
	if err := jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, width, 1)), nil); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

// testEvent 构造具有全局非连续序号的示例状态，事件时间单独指定以便验证离线补报。
func testEvent(run string, seq int, at int64, state string) message {
	return message{"runId": run, "moduleId": "local.test", "source": "boot", "seq": seq, "at": at, "state": state, "text": "检查结束", "progress": -1}
}

// TestAutomationHistory 验证顺序合并、首个 running 时间、轻量摘要、授权图片读取和严格的 72 小时期限。
func TestAutomationHistory(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	_, _, other := f.pair()
	now := time.Now().UnixMilli()
	frame := testJPEG(t, 320)
	first := testEvent("a", 42, now-5000, "running")
	first["image"] = frame
	final := testEvent("a", 45, now-3000, "success")
	batch := testBatch(final, first, testEvent("a", 44, now-4000, "running"), testEvent("a", 46, now, "running"), testEvent("a", 40, now-6000, "queued"),
		testEvent("old", 15, now-10000, "failed"), testEvent("b", 47, now-2000, "running"), testEvent("c", 48, now, "queued"),
		testEvent("expired", 9, now-automationTTL.Milliseconds(), "skipped"))
	for i := 0; i < 2; i++ {
		f.automationHTTP(syncPath, token, "", batch, 200)
	}
	summary := f.automationHTTP(viewPath+id, "", owner, nil, 200)
	if list := summary["runs"].([]any); len(list) != 4 || list[0].(map[string]any)["runId"] != "c" {
		t.Fatal(list)
	}
	live := f.automationHTTP(viewPath+id+"&live=1", "", owner, nil, 200)["runs"].([]any)
	if len(live) != 2 || live[0].(map[string]any)["runId"] != "b" {
		t.Fatal(live)
	}
	if a := live[1].(map[string]any); a["state"] != "success" || a["seq"] != float64(45) || a["startAt"] != float64(now-5000) || a["imageId"] != nil {
		t.Fatal(a)
	}
	path := viewPath + id + "&runId=a"
	events := f.automationHTTP(path, "", owner, nil, 200)["events"].([]any)
	if len(events) != 4 || events[0].(map[string]any)["state"] != "queued" || events[1].(map[string]any)["image"] != nil {
		t.Fatal(events)
	}
	imagePath := "/api/automation/images/" + events[1].(map[string]any)["imageId"].(string)
	readImage := func(cookie string, want int) {
		t.Helper()
		req := httptest.NewRequest("GET", f.srv.URL+imagePath, nil)
		if cookie != "" {
			req.AddCookie(&http.Cookie{Name: "rc_browser", Value: cookie})
		}
		w := httptest.NewRecorder()
		f.a.handler().ServeHTTP(w, req)
		if w.Code != want || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal(w.Code, w.Header())
		}
		if want == 200 && (!bytes.Equal(w.Body.Bytes(), frame) || w.Header().Get("Content-Type") != "image/jpeg") {
			t.Fatal("image changed")
		}
	}
	readImage("", 401)
	readImage(other, 404)
	readImage(owner, 200)
	f.automationHTTP(commandPath, "", owner, message{"id": "late", "deviceId": id, "action": "stop", "runId": "a"}, 409)
	f.automationHTTP(commandPath, "", owner, message{"id": "live", "deviceId": id, "action": "stop", "runId": "b"}, 200)
	if err := f.a.store.prune(time.Now().Add(automationTTL)); err != nil {
		t.Fatal(err)
	}
	readImage(owner, 404)
	if len(f.automationHTTP(path, "", owner, nil, 200)["events"].([]any)) != 0 {
		t.Fatal("expired history")
	}
}

// TestAutomationLimits 超界图像、无效字段和伪造设备标识均被拒绝，不能污染其他有效历史。
func TestAutomationLimits(t *testing.T) {
	f := setup(t)
	_, token, _ := f.pair()
	event := func() message { return testEvent("test", 1, time.Now().UnixMilli(), "running") }
	for _, pair := range []struct {
		key   string
		value any
	}{
		{"image", testJPEG(t, 1921)}, {"image", []byte("not jpeg")}, {"image", bytes.Repeat([]byte("x"), automationMaxImage+1)},
		{"runId", "../path"}, {"deviceId", "forged"}, {"source", "remote"}, {"state", "unknown"}, {"text", strings.Repeat("x", 2049)}, {"progress", 101}, {"seq", 0},
	} {
		e := event()
		e[pair.key] = pair.value
		f.automationHTTP(syncPath, token, "", testBatch(e), 400)
	}
	e := event()
	e["image"] = testJPEG(t, 1)
	f.automationHTTP(syncPath, token, "", testBatch(e, e), 400)
	f.automationHTTP(syncPath, token, "", testBatch(make([]message, 17)...), 400)
	f.automationHTTP(syncPath, token, "", message{}, 400)
	f.automationHTTP(syncPath, token, "", testBatch(e), 200)
}
