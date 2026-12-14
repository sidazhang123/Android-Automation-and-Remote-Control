// 自动化 HTTP 协议。所有任务由手机执行，协调服务只中转有期限的命令和有界的图文报告。
package main

import (
	"bytes"
	"compress/gzip"
	"database/sql"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"
)

const (
	automationTTL         = 72 * time.Hour
	automationCommandTTL  = 30 * time.Minute
	automationBatchSize   = 640 << 10
	automationMaxImage    = 300 << 10
	automationMaxCommands = 32
)

var (
	automationID = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,96}$`)
	// 全局限制并发解析图片及响应量。避免慢连接挤占媒体、信令的内存。
	automationUploads = make(chan struct{}, 4)
	automationViews   = make(chan struct{}, 8)
)

type automationModule struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description"`
}

type automationEvent struct {
	RunID    string `json:"runId"`
	ModuleID string `json:"moduleId"`
	Source   string `json:"source"`
	Seq      int64  `json:"seq"`
	At       int64  `json:"at"`
	State    string `json:"state"`
	Text     string `json:"text"`
	Progress int    `json:"progress"`
}

type automationReport struct {
	automationEvent
	Image []byte `json:"image,omitempty"`
}

type automationEntry struct {
	automationEvent
	ImageID string `json:"imageId,omitempty"`
}

type automationSummary struct {
	automationEvent
	StartAt int64 `json:"startAt"`
}

type automationBatch struct {
	Enabled *bool              `json:"enabled"`
	Modules []automationModule `json:"modules"`
	Acks    []string           `json:"acks"`
	Events  []automationReport `json:"events"`
}

type automationOrder struct {
	ID        string `json:"id"`
	Action    string `json:"action"`
	ModuleID  string `json:"moduleId"`
	RunID     string `json:"runId"`
	CreatedAt int64  `json:"createdAt"`
	ExpiresAt int64  `json:"expiresAt"`
}

type automationQueued struct {
	automationOrder
	Claimed bool `json:"claimed"`
}

type automationRequest struct {
	ID        string `json:"id"`
	DeviceID  string `json:"deviceId"`
	Action    string `json:"action"`
	ModuleID  string `json:"moduleId"`
	RunID     string `json:"runId"`
	CommandID string `json:"commandId"`
}

// valid 检查设备声明、事件字段和单批图像。限制像素数后再解码，避免高压缩比图片消耗过多内存。
func (b *automationBatch) valid(now time.Time) bool {
	if b.Enabled == nil || len(b.Modules) > 64 || len(b.Acks) > 128 || len(b.Events) > 16 {
		return false
	}
	ids := make(map[string]bool, len(b.Modules))
	for _, m := range b.Modules {
		if !automationID.MatchString(m.ID) || ids[m.ID] || m.Name == "" || len(m.Name) > 128 || len(m.Description) > 512 {
			return false
		}
		ids[m.ID] = true
	}
	for _, id := range b.Acks {
		if !automationID.MatchString(id) {
			return false
		}
	}
	seenImage := false
	for _, e := range b.Events {
		if !automationID.MatchString(e.RunID) || !automationID.MatchString(e.ModuleID) || e.Seq <= 0 || e.Seq > 1<<53-1 ||
			e.At <= 0 || e.At > now.Add(15*time.Minute).UnixMilli() || e.Progress < -1 || e.Progress > 100 || len(e.Text) > 2048 {
			return false
		}
		switch e.Source {
		case "boot", "daily", "after", "web", "phone":
		default:
			return false
		}
		switch e.State {
		case "queued", "running", "success", "failed", "cancelled", "skipped", "interrupted":
		default:
			return false
		}
		if e.Image == nil {
			continue
		}
		if seenImage || len(e.Image) > automationMaxImage {
			return false
		}
		seenImage = true
		c, err := jpeg.DecodeConfig(bytes.NewReader(e.Image))
		if err != nil || c.Width < 1 || c.Height < 1 || c.Width > 1920 || c.Height > 1920 {
			return false
		}
		if _, err = jpeg.Decode(bytes.NewReader(e.Image)); err != nil {
			return false
		}
	}
	return true
}

// valid 限定浏览器只能启动内置模块、停止单次运行或撤回未领取命令。
func (c automationRequest) valid() bool {
	if !automationID.MatchString(c.ID) || !automationID.MatchString(c.DeviceID) {
		return false
	}
	switch c.Action {
	case "start":
		return automationID.MatchString(c.ModuleID) && c.RunID == "" && c.CommandID == ""
	case "stop":
		return automationID.MatchString(c.RunID) && c.ModuleID == "" && c.CommandID == ""
	case "cancel":
		return automationID.MatchString(c.CommandID) && c.CommandID != c.ID && c.ModuleID == "" && c.RunID == ""
	}
	return false
}

// automationSlot 争取一个有限并发名额；调用者在整个响应发送后归还，过载时提示稍后重试。
func automationSlot(w http.ResponseWriter, slots chan struct{}) bool {
	select {
	case slots <- struct{}{}:
		return true
	default:
		w.Header().Set("Retry-After", "2")
		fault(w, 429, "rate_limit")
		return false
	}
}

// deviceAutomationSync 通过设备令牌确认归属。上报不修改待机代次、远控连接和会话。
func (a *app) deviceAutomationSync(w http.ResponseWriter, r *http.Request) {
	device, err := a.store.device(bearer(r))
	if errors.Is(err, sql.ErrNoRows) {
		fault(w, 401, "unauthorized")
		return
	}
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	if !automationSlot(w, automationUploads) {
		return
	}
	defer func() { <-automationUploads }()
	var b automationBatch
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, automationBatchSize))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&b) != nil || decoder.Decode(&struct{}{}) != io.EOF || !b.valid(time.Now()) {
		fault(w, 400, "invalid_request")
		return
	}
	orders, err := a.store.syncAutomation(device, &b)
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	respond(w, 200, message{"commands": orders})
}

// automationCommand 对单次请求冻结在线状态。事务提交后才向手机发提示，消息丢失可在下次同步补领。
func (a *app) automationCommand(w http.ResponseWriter, r *http.Request) {
	owner := browser(r)
	if owner == "" {
		fault(w, 401, "unpaired")
		return
	}
	var c automationRequest
	if !body(r, w, &c) {
		return
	}
	if !c.valid() {
		fault(w, 400, "invalid_request")
		return
	}
	a.hub.mu.Lock()
	p := a.hub.devices[c.DeviceID]
	code, err := a.store.enqueueAutomation(digest(owner), c, p != nil)
	if err == nil && code == "" && p != nil && c.Action != "cancel" {
		// 提示可以合并或丢弃。不能因通知积压而中断进行中的远控会话。
		select {
		case p.out <- message{"type": "automation-pending"}:
		default:
		}
	}
	a.hub.mu.Unlock()
	switch {
	case errors.Is(err, sql.ErrNoRows):
		fault(w, 403, "forbidden")
	case err != nil:
		fault(w, 500, "storage_error")
	case code == "queue_full":
		fault(w, 429, code)
	case code != "" && code != "duplicate":
		fault(w, 409, code)
	default:
		respond(w, 200, message{"ok": true})
	}
}

// viewAutomation 校验当前浏览器对单台设备的授权。无 runId 时只读目录和摘要，不返回图片内容。
func (a *app) viewAutomation(w http.ResponseWriter, r *http.Request) {
	owner := browser(r)
	if owner == "" {
		fault(w, 401, "unpaired")
		return
	}
	q := r.URL.Query()
	device, run := q.Get("deviceId"), q.Get("runId")
	if !automationID.MatchString(device) || len(q["deviceId"]) != 1 ||
		(q.Has("runId") && (!automationID.MatchString(run) || len(q["runId"]) != 1)) ||
		(q.Has("live") && (q.Get("live") != "1" || len(q["live"]) != 1 || run != "")) {
		fault(w, 400, "invalid_request")
		return
	}
	if !automationSlot(w, automationViews) {
		return
	}
	defer func() { <-automationViews }()
	data, err := a.store.automationView(digest(owner), device, run, q.Has("live"))
	if errors.Is(err, sql.ErrNoRows) {
		fault(w, 403, "forbidden")
		return
	}
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	// 浏览器在查看较长历史时周期性刷新。只压缩支持 gzip 的图文列表，单张 JPEG 沿用原字节。
	w.Header().Set("Vary", "Accept-Encoding")
	for _, encoding := range strings.Split(r.Header.Get("Accept-Encoding"), ",") {
		if strings.TrimSpace(encoding) == "gzip" {
			w.Header().Set("Content-Type", "application/json; charset=utf-8")
			w.Header().Set("Content-Encoding", "gzip")
			wr := gzip.NewWriter(w)
			defer wr.Close()
			_ = json.NewEncoder(wr).Encode(data)
			return
		}
	}
	respond(w, 200, data)
}

// viewAutomationImage 从设备配对授权关联的图片中按随机标识读取。图片不可公开缓存，失效和越权均返回不存在。
func (a *app) viewAutomationImage(w http.ResponseWriter, r *http.Request) {
	owner := browser(r)
	if owner == "" {
		fault(w, 401, "unpaired")
		return
	}
	id := r.PathValue("id")
	if !automationID.MatchString(id) {
		fault(w, 404, "not_found")
		return
	}
	if !automationSlot(w, automationViews) {
		return
	}
	defer func() { <-automationViews }()
	var data []byte
	now := time.Now()
	err := a.store.db.QueryRow(`SELECT i.data FROM automation_images i JOIN grants g ON g.device=i.device
   WHERE i.id=? AND g.browser=? AND g.exp>? AND i.expires>?`, id, digest(owner), now.Unix(), now.UnixMilli()).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		fault(w, 404, "not_found")
		return
	}
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
	w.Header().Set("Content-Type", "image/jpeg")
	_, _ = w.Write(data)
}
