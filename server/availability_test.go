package main

import (
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// Preserve the offline browser's mailbox even when a stale check or socket arrives.
func TestAvailabilityOrdering(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	view := func(want string) {
		t.Helper()
		deadline := time.Now().Add(time.Second)
		for {
			status, list, _ := f.request("/api/devices", "", owner, nil)
			d := list["devices"].([]any)[0].(map[string]any)
			if status == 200 && d["availability"] == want && d["online"] == (want == "connectable") && (d["standbySeenAt"] != nil) == (want == "wakeable") {
				return
			}
			if time.Now().After(deadline) {
				t.Fatalf("want %s, got %v", want, d)
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
	check := func(path string, b message, want bool) {
		t.Helper()
		n, reply, _ := f.request("/api/device/wake-check"+path, token, "", b)
		if n != 200 || reply["pending"] != want {
			t.Fatal(n, reply, want)
		}
	}
	ws := func(n int) *websocket.Conn {
		t.Helper()
		h := http.Header{"Authorization": {"Bearer " + token}}
		path := "ws" + strings.TrimPrefix(f.srv.URL, "http") + "/ws?standbyRevision=" + strconv.Itoa(n)
		c, _, err := websocket.DefaultDialer.Dial(path, h)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	view("offline")
	check("", message{}, false)
	view("wakeable")
	p := f.ws(token, "")
	gateBarrier(t, p)
	view("connectable")
	check("", message{}, false)
	p.Close()
	view("offline")
	p = ws(10)
	gateBarrier(t, p)
	view("connectable")
	check("", message{"standby": "enter", "revision": 11}, false)
	view("wakeable")
	if n, reply, _ := f.request("/api/wake", "", owner, message{"deviceId": id}); n != 200 || reply["pending"] != true {
		t.Fatal(n, reply)
	}
	check("?standby=check&revision=12", message{}, true)
	check("", message{"standby": "stop", "revision": 14}, false)
	check("?standby=check&revision=13", message{}, false)
	check("", message{}, false)
	p = ws(13)
	p.SetReadDeadline(time.Now().Add(time.Second))
	if _, _, err := p.ReadMessage(); err == nil {
		t.Fatal("stale socket accepted")
	}
	view("offline")
	check("", message{"standby": "enter", "revision": 15}, true)
	view("wakeable")
	p = ws(16)
	gateBarrier(t, p)
	view("connectable")
	p.Close()
	view("offline")
	check("?standby=check&revision=12", message{}, false)
	view("offline")
	check("?standby=check&revision=17", message{}, false)
	view("wakeable")
	for _, path := range []string{"?standby=check", "?standby=check&revision=0", "?standby=stop&revision=18", "?standby=check&revision=18&revision=19"} {
		if n, _, _ := f.request("/api/device/wake-check"+path, token, "", message{}); n != 400 {
			t.Fatal(path, n)
		}
	}
}

func TestAvailabilityMigrationExpiryAndRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "existing.db")
	s, err := openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	id, _, err := s.register("owned test device")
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
	if _, err = s.db.Exec("DROP TABLE device_standby"); err != nil {
		t.Fatal(err)
	}
	if err = s.db.Close(); err != nil {
		t.Fatal(err)
	}
	s, err = openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	view := func(state string) {
		t.Helper()
		rows, err := s.list(digest(browser))
		if err != nil || len(rows) != 1 || rows[0].Availability != state {
			t.Fatal(rows, err)
		}
	}
	view("offline")
	now := time.Now()
	apply := func(mode string, revision int64, at time.Time, valid bool) {
		t.Helper()
		got, err := s.standbyEvent(id, mode, revision, at)
		if err != nil || got != valid {
			t.Fatal(mode, revision, got, err)
		}
	}
	apply("enter", 20, now.Add(-standbyValidity), true)
	view("offline")
	apply("enter", 20, now, true)
	view("offline")
	apply("check", 21, now, true)
	if err = s.db.Close(); err != nil {
		t.Fatal(err)
	}
	s, err = openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.db.Close()
	view("wakeable")
	apply("stop", 22, now, true)
	apply("check", 21, now, false)
	view("offline")
	apply("connected", 0, now, true)
	apply("check", 0, now.Add(-time.Second), false)
	apply("check", 0, now, true)
	apply("enter", 20, now, false)
	view("wakeable")
}
