// 通过临时协调器验证设备可用性、唤醒报告排序、配对隔离与电量快照的生命周期。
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
		got, err := s.standbyEvent(id, standbyEvent{Standby: mode, Revision: revision}, at)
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

// TestStandbyBattery 走手机的两种上报格式，覆盖电量边界、重复和乱序报告、无读数、重连、停止和配对隔离。
func TestStandbyBattery(t *testing.T) {
	f := setup(t)
	_, token, owner := f.pair()
	_, _, other := f.pair()
	report := func(query string, body message, want int) {
		t.Helper()
		if n, out, _ := f.request("/api/device/wake-check"+query, token, "", body); n != want {
			t.Fatal(query, body, n, out)
		}
	}
	view := func(cookie, status string, percent int) int64 {
		t.Helper()
		n, out, _ := f.request("/api/devices", "", cookie, nil)
		if n != 200 || len(out["devices"].([]any)) != 1 {
			t.Fatal(n, out)
		}
		d := out["devices"].([]any)[0].(map[string]any)
		if d["availability"] != status || (d["standbySeenAt"] != nil) != (status == "wakeable") {
			t.Fatal(status, d)
		}
		p, haveP := d["batteryPercent"]
		at, haveAt := d["batteryAt"]
		if percent < 0 {
			if haveP || haveAt {
				t.Fatal("无读数时不应返回电量字段", d)
			}
			return 0
		}
		if p != float64(percent) || !haveAt || (status == "wakeable" && at != d["standbySeenAt"]) {
			t.Fatal(percent, d)
		}
		return int64(at.(float64))
	}
	report("", message{}, 200)
	view(owner, "wakeable", -1)
	report("?batteryPercent=0", message{"standby": "enter", "revision": 1}, 200)
	view(owner, "wakeable", 0)
	view(other, "offline", -1)
	for _, bad := range []string{"", "-1", "101", "256", "4.5", "zero", "2&batteryPercent=4"} {
		report("?standby=check&revision=2&batteryPercent="+bad, message{}, 400)
	}
	report("?batteryPercent=80", message{"standby": "stop", "revision": 2}, 400)
	report("", message{"standby": "enter", "revision": 2, "batteryPercent": 80}, 400)
	view(owner, "wakeable", 0)
	report("?standby=check&revision=2&batteryPercent=100", message{}, 200)
	at := view(owner, "wakeable", 100)
	report("?standby=check&revision=2&batteryPercent=1", message{}, 200)
	report("", message{"standby": "stop", "revision": 1}, 200)
	view(owner, "wakeable", 100)
	header := http.Header{"Authorization": {"Bearer " + token}}
	path := "ws" + strings.TrimPrefix(f.srv.URL, "http") + "/ws?standbyRevision=3"
	c, _, err := websocket.DefaultDialer.Dial(path, header)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	gateBarrier(t, c)
	if view(owner, "connectable", 100) != at {
		t.Fatal("上线时不得刷新报告时间")
	}
	report("?standby=check&revision=4", message{}, 200)
	view(owner, "wakeable", -1)
	report("?standby=check&revision=5&batteryPercent=57", message{}, 200)
	view(owner, "wakeable", 57)
	report("", message{"standby": "stop", "revision": 6}, 200)
	report("?standby=check&revision=5&batteryPercent=58", message{}, 200)
	view(owner, "offline", -1)
}

// TestStandbyBatteryPersistence 在无电量表的旧库升级后验证过期、重放、事务回滚及重启后的时间戳。
func TestStandbyBatteryPersistence(t *testing.T) {
	f := setup(t)
	id, _, owner := f.pair()
	s := f.a.store
	var path string
	if err := s.db.QueryRow("SELECT file FROM pragma_database_list WHERE name='main'").Scan(&path); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec("DROP TABLE device_battery"); err != nil {
		t.Fatal(err)
	}
	reopen := func() {
		t.Helper()
		if err := s.db.Close(); err != nil {
			t.Fatal(err)
		}
		fresh, err := openStore(path)
		if err != nil {
			t.Fatal(err)
		}
		s = fresh
		t.Cleanup(func() { fresh.db.Close() })
	}
	reopen()
	now := time.Now()
	value := 67
	ev := standbyEvent{Standby: "check", Revision: 8, batteryPercent: &value}
	if ok, err := s.standbyEvent(id, ev, now.Add(-standbyValidity)); err != nil || !ok {
		t.Fatal(err)
	}
	if ok, err := s.standbyEvent(id, ev, now); err != nil || !ok {
		t.Fatal(err)
	}
	if rows, err := s.list(digest(owner)); err != nil || len(rows) != 1 || rows[0].BatteryAt != 0 || rows[0].BatteryPercent != nil {
		t.Fatal("相同修订号不能延长电量有效期", rows, err)
	}
	ev.Revision++
	value = 101
	if _, err := s.standbyEvent(id, ev, now); err == nil {
		t.Fatal("越界读数应回滚整个事务")
	}
	value = 44
	if ok, err := s.standbyEvent(id, ev, now); err != nil || !ok {
		t.Fatal(err)
	}
	reopen()
	rows, err := s.list(digest(owner))
	if err != nil || len(rows) != 1 || rows[0].BatteryAt != now.Unix() || rows[0].BatteryPercent == nil || *rows[0].BatteryPercent != value {
		t.Fatal("持久化的电量或报告时间不符", rows, err)
	}
}
