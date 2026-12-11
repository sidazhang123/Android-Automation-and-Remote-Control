// 待机登记的回归测试覆盖真实 HTTP 鉴权、休眠检查、持久化及授权撤销。
package main

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestWakeRegistrationWhileAttaching 验证上线和登记同时到达时，队列与通知仅完成一次。
func TestWakeRegistrationWhileAttaching(t *testing.T) {
	f := setup(t)
	id, _, owner := f.pair()
	start := make(chan struct{})
	done := make(chan struct{})
	var notifications [][]byte
	f.a.hub.wakeReady = func(_ string, owners [][]byte) { notifications = owners }
	go func() {
		defer close(done)
		<-start
		f.a.hub.attach(&peer{device: id, done: make(chan struct{})})
	}()
	close(start)
	n, out, _ := f.request("/api/wake", "", owner, message{"deviceId": id})
	<-done
	if n != 200 {
		t.Fatal(n, out)
	}
	if out["pending"] == true {
		if len(notifications) != 1 || !bytes.Equal(notifications[0], digest(owner)) {
			t.Fatal("lost or duplicated notification")
		}
	} else if out["pending"] != false || len(notifications) != 0 {
		t.Fatal("queued a notification for an already connected device")
	}
	pending, err := f.a.store.pendingWake(id, time.Now())
	if err != nil || pending {
		t.Fatal("stale wake after device attach", err)
	}
}

// TestWakeHTTP 检查仅有效配对可登记，只有指定设备的已认证信令上线才确认唤醒。
func TestWakeHTTP(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	_, otherToken, outsider := f.pair()
	request := message{"deviceId": id}
	for _, invalid := range []struct {
		path, token, owner string
		body               message
		want               int
	}{
		{"/api/wake", "", "", request, 401},
		{"/api/wake", "", outsider, request, 403},
		{"/api/device/wake-check", "", owner, message{}, 401},
		{"/api/device/wake-check", otherToken, "", message{"deviceId": id}, 400},
	} {
		if got, _, _ := f.request(invalid.path, invalid.token, invalid.owner, invalid.body); got != invalid.want {
			t.Fatalf("%s: got %d, want %d", invalid.path, got, invalid.want)
		}
	}
	for _, origin := range []string{"", "https://foreign.example"} {
		req := httptest.NewRequest("POST", f.srv.URL+"/api/wake", strings.NewReader(`{"deviceId":"`+id+`"}`))
		req.AddCookie(&http.Cookie{Name: "rc_browser", Value: owner})
		req.Header.Set("Origin", origin)
		out := httptest.NewRecorder()
		f.a.handler().ServeHTTP(out, req)
		if out.Code != 403 {
			t.Fatal("accepted wake without matching Origin")
		}
	}
	check := func(token string, pending bool) {
		t.Helper()
		n, m, _ := f.request("/api/device/wake-check", token, "", message{})
		if n != 200 || m["pending"] != pending {
			t.Fatalf("check %d %v, want pending %t", n, m, pending)
		}
	}
	n, saved, _ := f.request("/api/wake", "", owner, request)
	if n != 200 || saved["pending"] != true || saved["expiresAt"] == nil {
		t.Fatalf("save %d %v", n, saved)
	}
	check(otherToken, false)
	check(token, true)
	check(token, true)
	// 两个浏览器均已配对同一手机，列表与取消操作仍必须各自独立。
	_, pairing, _ := f.request("/api/device/pairing", token, "", message{})
	_, _, second := f.request("/api/pair", "", "", message{"code": pairing["code"]})
	n, list, _ := f.request("/api/devices", "", second, nil)
	if n != 200 || list["devices"].([]any)[0].(map[string]any)["wakeExpiresAt"] != nil {
		t.Fatal("visible request for different browser")
	}
	_, _, _ = f.request("/api/wake", "", second, request)
	_, _, _ = f.request("/api/wake", "", owner, message{"deviceId": id, "cancel": true})
	check(token, true)
	phone := f.ws(token, "")
	send(t, phone, message{"type": "ping"})
	recv(t, phone, "pong")
	check(token, false)
	// 离线列表的旧快照在手机已上线后触发点击时，立即返回已就绪。
	if n, reply, _ := f.request("/api/wake", "", owner, request); n != 200 || reply["pending"] != false {
		t.Fatalf("stale list incorrectly queued another wake: %d %v", n, reply)
	}
	check(token, false)
	if n, _, _ = f.request("/api/wake", "", outsider, request); n != 403 {
		t.Fatal("online response exposed to unpaired browser")
	}
	phone.Close()
	// 等待真实设备信令的异步离线处理，再检查撤销会清理已持久化的请求。
	deadline := time.Now().Add(3 * time.Second)
	for {
		n, reply, _ := f.request("/api/wake", "", owner, request)
		if n == 200 && reply["pending"] == true {
			break
		}
		if n != 200 || time.Now().After(deadline) {
			t.Fatal("phone failed to detach")
		}
		time.Sleep(20 * time.Millisecond)
	}
	_, _, _ = f.request("/api/device/revoke", token, "", message{})
	check(token, false)
	if n, _, _ = f.request("/api/wake", "", owner, request); n != 403 {
		t.Fatal("revoked browser retained wake access")
	}
}

// TestWakePersistenceAndExpiry 检查重启和重复领取，不延长有效期，超时后需重新登记。
func TestWakePersistenceAndExpiry(t *testing.T) {
	path := filepath.Join(t.TempDir(), "standby.sqlite")
	s, err := openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	id, _, err := s.register("fixture")
	if err != nil {
		t.Fatal(err)
	}
	code, _, err := s.pairing(id)
	if err != nil {
		t.Fatal(err)
	}
	browser, _, err := s.pair(code, "")
	if err != nil {
		t.Fatal(err)
	}
	owner := digest(browser)
	now := time.Now()
	exp, err := s.setWake(owner, id, false, now)
	if err != nil || exp != now.Add(wakeLifetime).Unix() {
		t.Fatal(exp, err)
	}
	if err := s.db.Close(); err != nil {
		t.Fatal(err)
	}
	s, err = openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.db.Close()
	list, err := s.list(owner)
	if err != nil || len(list) != 1 || list[0].WakeExpiresAt != exp {
		t.Fatal(list, err)
	}
	if retry, err := s.setWake(owner, id, false, now.Add(time.Minute)); err != nil || retry != exp {
		t.Fatal(retry, err)
	}
	if pending, err := s.pendingWake(id, time.Unix(exp, 0)); err != nil || pending {
		t.Fatal(pending, err)
	}
	newNow := time.Unix(exp, 0)
	if next, err := s.setWake(owner, id, false, newNow); err != nil || next != newNow.Add(wakeLifetime).Unix() {
		t.Fatal(next, err)
	}
	if _, err := s.db.Exec("UPDATE grants SET exp=? WHERE browser=? AND device=?", now.Unix(), owner, id); err != nil {
		t.Fatal(err)
	}
	if pending, err := s.pendingWake(id, newNow); err != nil || pending {
		t.Fatal(pending, err)
	}
}
