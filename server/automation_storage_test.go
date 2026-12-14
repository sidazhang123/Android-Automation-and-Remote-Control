// 自动化入口和持久化策略回归。使用临时数据库及模拟入口，验证重启、限额和有效期边界。
package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

// TestAutomationPortal 验证私有设备入口仅接受设备令牌，网页入口要求登录及当前配对，图片遵守同一范围。
func TestAutomationPortal(t *testing.T) {
	t.Setenv("RC_PORTAL_ORIGIN", "https://127.0.0.1:3389")
	t.Setenv("RC_DEVICE_SOCKET", filepath.Join(t.TempDir(), "device.sock"))
	f := portalFixture(t)
	device, token, err := f.a.store.register("fixture")
	if err != nil {
		t.Fatal(err)
	}
	code, _, err := f.a.store.pairing(device)
	if err != nil {
		t.Fatal(err)
	}
	owner, _, err := f.a.store.pair(code, "")
	if err != nil {
		t.Fatal(err)
	}
	login := f.a.cfg.portal.cookie(time.Now().Add(time.Hour))
	browser := &http.Cookie{Name: "rc_browser", Value: owner}
	cfg := f.a.cfg
	req := func(private bool, origin, method, path string, deviceToken string, cookies ...*http.Cookie) int {
		t.Helper()
		data, _ := json.Marshal(testBatch())
		r := httptest.NewRequest(method, origin+path, bytes.NewReader(data))
		r.Header.Set("X-Real-IP", "192.0.2.1")
		if deviceToken != "" {
			r.Header.Set("Authorization", "Bearer "+deviceToken)
		}
		for _, c := range cookies {
			r.AddCookie(c)
		}
		out := httptest.NewRecorder()
		f.a.transportHandler(private).ServeHTTP(out, r)
		return out.Code
	}
	if req(true, cfg.origin, "POST", syncPath, token) != 200 || req(true, cfg.origin, "POST", syncPath, "", browser, login) != 401 {
		t.Fatal("device authentication failed")
	}
	if req(false, cfg.portalOrigin, "POST", "/new_rc"+syncPath, token, login, browser) != 404 || req(false, cfg.origin, "POST", syncPath, token) != 404 {
		t.Fatal("device path leaked")
	}
	url := "/new_rc" + viewPath + device
	if req(false, cfg.portalOrigin, "GET", url, "", browser, login) != 200 || req(false, cfg.portalOrigin, "GET", url, "", browser) != 401 || req(false, cfg.portalOrigin, "GET", url, "", login) != 401 {
		t.Fatal("authorization mismatch")
	}
	if req(false, cfg.portalOrigin, "GET", "/new_rc/api/automation/images/opaque", "", browser) != 401 || req(true, cfg.origin, "GET", url, token) != 404 {
		t.Fatal("browser route leaked")
	}
}

// TestAutomationRestart 模拟领取响应丢失后服务重启，保证重复领取沿用编号和过期时间，回执后不再重发。
func TestAutomationRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.db")
	s, err := openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	device, _, err := s.register("test")
	if err != nil {
		t.Fatal(err)
	}
	code, _, err := s.pairing(device)
	if err != nil {
		t.Fatal(err)
	}
	browser, _, err := s.pair(code, "")
	if err != nil {
		t.Fatal(err)
	}
	enabled := true
	b := automationBatch{Enabled: &enabled, Modules: []automationModule{{ID: "test", Name: "测试"}}}
	if _, err = s.syncAutomation(device, &b); err != nil {
		t.Fatal(err)
	}
	request := automationRequest{DeviceID: device, ID: "one", Action: "start", ModuleID: "test"}
	if status, err := s.enqueueAutomation(digest(browser), request, true); status != "" || err != nil {
		t.Fatal(status, err)
	}
	before, err := s.syncAutomation(device, &b)
	if err != nil || len(before) != 1 {
		t.Fatal(before, err)
	}
	if err = s.db.Close(); err != nil {
		t.Fatal(err)
	}
	s, err = openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.db.Close()
	after, err := s.syncAutomation(device, &b)
	if err != nil || len(after) != 1 || before[0] != after[0] {
		t.Fatal(after, err)
	}
	b.Acks = []string{before[0].ID}
	if q, err := s.syncAutomation(device, &b); err != nil || len(q) != 0 {
		t.Fatal(q, err)
	}
	if pending, err := s.pendingAutomation(device, time.Now()); err != nil || pending {
		t.Fatal(pending, err)
	}
}

// TestAutomationRetention 使用小型测试帧模拟触发容量阈值，避免实际创建数百兆的测试数据库。
func TestAutomationRetention(t *testing.T) {
	f := setup(t)
	device, token, owner := f.pair()
	db := f.a.store.db
	now := time.Now().UnixMilli()
	frame := testJPEG(t, 2)
	initial := testEvent("active", 72, now-1500, "running")
	initial["image"] = frame
	f.automationHTTP(syncPath, token, "", testBatch(initial), 200)
	if _, err := db.Exec("UPDATE automation_images SET size=?", automationDeviceImageBytes); err != nil {
		t.Fatal(err)
	}
	newer := testEvent("active", 73, now-1000, "running")
	newer["image"] = frame
	f.automationHTTP(syncPath, token, "", testBatch(newer), 200)
	events := f.automationHTTP(viewPath+device+"&runId=active", "", owner, nil, 200)["events"].([]any)
	if len(events) != 2 || events[0].(map[string]any)["imageId"] != nil || events[1].(map[string]any)["imageId"] == nil {
		t.Fatal(events)
	}
	if _, err := db.Exec("UPDATE automation_images SET expires=?", now-1); err != nil {
		t.Fatal(err)
	}
	image := events[1].(map[string]any)["imageId"].(string)
	f.automationHTTP("/api/automation/images/"+image, "", owner, nil, 404)
	tx, err := db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	one := automationReport{automationEvent: automationEvent{RunID: "active", ModuleID: "local.test", Source: "boot", State: "running", At: now}}
	eventsBatch := []automationReport{}
	for i := 0; i < 520; i++ {
		one.Seq = int64(i + 74)
		eventsBatch = append(eventsBatch, one)
	}
	one.State = "success"
	for i := 0; i < 105; i++ {
		one.Seq++
		one.RunID = "finished" + strconv.Itoa(i)
		eventsBatch = append(eventsBatch, one)
	}
	if err = saveAutomationEvents(tx, device, eventsBatch, time.Now()); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	events = f.automationHTTP(viewPath+device+"&runId=active", "", owner, nil, 200)["events"].([]any)
	if len(events) != 512 {
		t.Fatal("retained events", len(events))
	}
	summaries := f.automationHTTP(viewPath+device, "", owner, nil, 200)["runs"].([]any)
	if len(summaries) != 101 {
		t.Fatal("active instance lost", len(summaries))
	}
	last := summaries[len(summaries)-1].(map[string]any)
	if last["runId"] != "active" || last["startAt"] != float64(now-1500) {
		t.Fatal(last)
	}
}
