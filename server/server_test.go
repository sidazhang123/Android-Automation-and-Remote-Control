package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

type fixture struct {
	t   *testing.T
	srv *httptest.Server
	a   *app
}

func setup(t *testing.T) *fixture {
	t.Helper()
	s, e := openStore(filepath.Join(t.TempDir(), "state.sqlite"))
	if e != nil {
		t.Fatal(e)
	}
	srv := httptest.NewUnstartedServer(nil)
	host := srv.Listener.Addr().String()
	c := config{origin: "http://" + host, host: host, web: t.TempDir(), enrollment: secret(32), stun: []string{"stun:stun.example.test:3478"}, turn: []string{"turn:turn.example.test:3478"}, turnSecret: secret(32)}
	a := &app{cfg: c, store: s, rates: map[string]rateWindow{}}
	a.hub = newHub(s, c)
	srv.Config.Handler = a.handler()
	srv.Start()
	t.Cleanup(func() { srv.Close(); s.db.Close() })
	return &fixture{t, srv, a}
}
func (f *fixture) request(path, token, cookie string, b message) (int, message, string) {
	f.t.Helper()
	data, _ := json.Marshal(b)
	method := "POST"
	if b == nil {
		method = "GET"
	}
	req, e := http.NewRequest(method, f.srv.URL+path, bytes.NewReader(data))
	if e != nil {
		f.t.Fatal(e)
	}
	req.Header.Set("Origin", f.srv.URL)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if cookie != "" {
		req.Header.Set("Cookie", "rc_browser="+cookie)
	}
	resp, e := f.srv.Client().Do(req)
	if e != nil {
		f.t.Fatal(e)
	}
	defer resp.Body.Close()
	var out message
	if e = json.NewDecoder(resp.Body).Decode(&out); e != nil {
		f.t.Fatal(e)
	}
	var c string
	for _, v := range resp.Cookies() {
		if v.Name == "rc_browser" {
			c = v.Value
			if !v.HttpOnly || v.SameSite != http.SameSiteStrictMode {
				f.t.Fatal("weak cookie flags")
			}
		}
	}
	return resp.StatusCode, out, c
}
func (f *fixture) pair() (id, token, owner string) {
	f.t.Helper()
	n, reg, _ := f.request("/api/device/register", "", "", message{"enrollmentToken": f.a.cfg.enrollment, "name": "test phone"})
	if n != 200 {
		f.t.Fatal(reg)
	}
	token = reg["deviceToken"].(string)
	id = reg["deviceId"].(string)
	n, m, _ := f.request("/api/device/pairing", token, "", message{})
	if n != 200 {
		f.t.Fatal(m)
	}
	b := message{"code": m["code"]}
	n, _, owner = f.request("/api/pair", "", "", b)
	if n != 200 || owner == "" {
		f.t.Fatal("pair failed")
	}
	n, _, _ = f.request("/api/pair", "", "", b)
	if n != 403 {
		f.t.Fatal("code replay accepted")
	}
	return
}
func (f *fixture) ws(token, cookie string) *websocket.Conn {
	f.t.Helper()
	h := http.Header{}
	if token != "" {
		h.Set("Authorization", "Bearer "+token)
	} else {
		h.Set("Cookie", "rc_browser="+cookie)
		h.Set("Origin", f.srv.URL)
	}
	c, _, e := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(f.srv.URL, "http")+"/ws", h)
	if e != nil {
		f.t.Fatal(e)
	}
	f.t.Cleanup(func() { c.Close() })
	return c
}
func recv(t *testing.T, c *websocket.Conn, kind string) message {
	t.Helper()
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	var m message
	if err := c.ReadJSON(&m); err != nil {
		t.Fatal(err)
	}
	if m["type"] != kind {
		t.Fatalf("expected %s, got %v", kind, m["type"])
	}
	return m
}
func send(t *testing.T, c *websocket.Conn, m message) {
	t.Helper()
	if e := c.WriteJSON(m); e != nil {
		t.Fatal(e)
	}
}
func TestSessionRolesRelayAndRevoke(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	_, _, outsider := f.pair()
	phone, web, other := f.ws(token, ""), f.ws("", owner), f.ws("", outsider)
	send(t, other, message{"type": "connect", "deviceId": id})
	if recv(t, other, "error")["code"] != "forbidden" {
		t.Fatal("foreign device")
	}
	send(t, web, message{"type": "connect", "deviceId": id})
	m := recv(t, web, "session")
	recv(t, phone, "session")
	sid := m["sessionId"].(string)
	if len(m["iceServers"].([]any)) != 1 || strings.Contains(m["iceServers"].([]any)[0].(map[string]any)["urls"].([]any)[0].(string), "turn") {
		t.Fatal("premature TURN")
	}
	send(t, web, message{"type": "relay", "sessionId": sid})
	recv(t, web, "error")
	send(t, phone, message{"type": "ready", "sessionId": sid})
	recv(t, web, "ready")
	send(t, phone, message{"type": "offer", "sessionId": sid, "sdp": "v=0\r\n"})
	recv(t, phone, "error")
	send(t, web, message{"type": "offer", "sessionId": sid, "sdp": "v=0\r\n"})
	recv(t, phone, "offer")
	send(t, phone, message{"type": "answer", "sessionId": sid, "sdp": "v=0\r\n"})
	recv(t, web, "answer")
	send(t, web, message{"type": "candidate", "sessionId": sid, "candidate": message{"candidate": "candidate:1 1 udp 100 192.0.2.1 9000 typ host", "sdpMid": "0", "sdpMLineIndex": 0}})
	recv(t, phone, "candidate")
	send(t, web, message{"type": "relay", "sessionId": sid})
	r := recv(t, web, "relay")
	recv(t, phone, "relay")
	ice := r["iceServers"].([]any)[0].(map[string]any)
	mac := hmac.New(sha1.New, []byte(f.a.cfg.turnSecret))
	mac.Write([]byte(ice["username"].(string)))
	if ice["credential"] != base64.StdEncoding.EncodeToString(mac.Sum(nil)) {
		t.Fatal("invalid TURN HMAC")
	}
	n, _, _ := f.request("/api/device/revoke", token, "", message{})
	if n != 200 {
		t.Fatal(n)
	}
	recv(t, phone, "end")
	recv(t, web, "end")
	send(t, web, message{"type": "connect", "deviceId": id})
	if recv(t, web, "error")["code"] != "forbidden" {
		t.Fatal("revocation failed")
	}
}
func TestDirectOnlyAndDisconnect(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	p, w := f.ws(token, ""), f.ws("", owner)
	send(t, w, message{"type": "connect", "deviceId": id, "directOnly": true})
	sid := recv(t, w, "session")["sessionId"]
	recv(t, p, "session")
	send(t, p, message{"type": "ready", "sessionId": sid})
	recv(t, w, "ready")
	send(t, w, message{"type": "offer", "sessionId": sid, "sdp": "v=0"})
	recv(t, p, "offer")
	send(t, w, message{"type": "relay", "sessionId": sid})
	if recv(t, w, "error")["code"] != "relay_denied" {
		t.Fatal("direct-only failed")
	}
	w.Close()
	if recv(t, p, "end")["reason"] != "peer_disconnected" {
		t.Fatal("disconnect not propagated")
	}
}
func TestHTTPFailureModes(t *testing.T) {
	f := setup(t)
	if n, _, _ := f.request("/api/device/register", "", "", message{"name": "x", "enrollmentToken": "bad"}); n != 403 {
		t.Fatal(n)
	}
	if n, _, _ := f.request("/api/devices", "", "", nil); n != 401 {
		t.Fatal(n)
	}
	if n, _, _ := f.request("/api/device/pairing", "wrong", "", message{}); n != 401 {
		t.Fatal(n)
	}
	req, _ := http.NewRequest("POST", f.srv.URL+"/api/pair", strings.NewReader("{}"))
	req.Header.Set("Origin", "https://other.invalid")
	resp, e := f.srv.Client().Do(req)
	if e != nil {
		t.Fatal(e)
	}
	resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatal("cross origin allowed")
	}
}

func TestOneRelaySlotAndExpiry(t *testing.T) {
	f := setup(t)
	start := func() (*websocket.Conn, *websocket.Conn, any) {
		id, token, owner := f.pair()
		p, w := f.ws(token, ""), f.ws("", owner)
		send(t, w, message{"type": "connect", "deviceId": id})
		sid := recv(t, w, "session")["sessionId"]
		recv(t, p, "session")
		send(t, p, message{"type": "ready", "sessionId": sid})
		recv(t, w, "ready")
		send(t, w, message{"type": "offer", "sessionId": sid, "sdp": "v=0"})
		recv(t, p, "offer")
		return p, w, sid
	}
	p1, w1, s1 := start()
	p2, w2, s2 := start()
	send(t, w1, message{"type": "relay", "sessionId": s1})
	recv(t, w1, "relay")
	recv(t, p1, "relay")
	send(t, w2, message{"type": "relay", "sessionId": s2})
	if recv(t, w2, "error")["code"] != "relay_busy" {
		t.Fatal("quota")
	}
	send(t, w1, message{"type": "end", "sessionId": s1})
	recv(t, p1, "end")
	recv(t, w1, "end")
	send(t, w2, message{"type": "relay", "sessionId": s2})
	recv(t, p2, "relay")
	recv(t, w2, "relay")
	if _, e := f.a.store.db.Exec("UPDATE grants SET exp=0"); e != nil {
		t.Fatal(e)
	}
	send(t, w2, message{"type": "relay", "sessionId": s2})
	if recv(t, w2, "end")["reason"] != "authorization_expired" {
		t.Fatal("expired grant survived")
	}
}
func TestPersistentAuthAndExpiredPairing(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.sqlite")
	s, e := openStore(path)
	if e != nil {
		t.Fatal(e)
	}
	id, token, e := s.register("device")
	if e != nil {
		t.Fatal(e)
	}
	code, _, e := s.pairing(id)
	if e != nil {
		t.Fatal(e)
	}
	owner, _, e := s.pair(code, "")
	if e != nil {
		t.Fatal(e)
	}
	s.db.Close()
	s, e = openStore(path)
	if e != nil {
		t.Fatal(e)
	}
	defer s.db.Close()
	if d, e := s.device(token); e != nil || d != id || !s.grant(digest(owner), id) {
		t.Fatal("authorized state not restored")
	}
	code, _, e = s.pairing(id)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.db.Exec("UPDATE pairing SET exp=0"); e != nil {
		t.Fatal(e)
	}
	if _, _, e = s.pair(code, ""); e == nil {
		t.Fatal("expired code accepted")
	}
}

func TestOnlyDeviceWakeReasonsAreForwarded(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	phone, web := f.ws(token, ""), f.ws("", owner)
	for _, test := range []struct {
		sender       *websocket.Conn
		reason, want string
	}{
		{phone, "wake_failed", "wake_failed"}, {phone, "local_unlock_required", "local_unlock_required"},
		{phone, "wake_timeout", "wake_timeout"}, {phone, "some private detail", "peer_ended"},
		{web, "local_unlock_required", "peer_ended"},
	} {
		send(t, web, message{"type": "connect", "deviceId": id})
		sid := recv(t, web, "session")["sessionId"]
		recv(t, phone, "session")
		send(t, test.sender, message{"type": "end", "sessionId": sid, "reason": test.reason})
		for _, c := range []*websocket.Conn{phone, web} {
			if got := recv(t, c, "end")["reason"]; got != test.want {
				t.Fatalf("end reason %q, want %q", got, test.want)
			}
		}
	}
}
