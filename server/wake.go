// 待机控制只登记已配对用户的唤醒意图；媒体和设备控制沿用原有会话。
package main

import (
	"database/sql"
	"errors"
	"net/http"
	"strconv"
	"time"
)

// 允许跨过一次错过的十分钟设备检查；查询或重试不自动延长期限。
const wakeLifetime = 30 * time.Minute

// A missing or late alarm is possible even if the last authenticated check succeeded.
const standbyValidity = 30 * time.Minute

type standbyEvent struct {
	Standby  string `json:"standby"`
	Revision int64  `json:"revision"`
}

// The unchanged {} body also works on older servers. New clients put check ordering
// in the query, while enter and stop use a body older servers safely reject.
func (ev *standbyEvent) parse(r *http.Request) bool {
	q := r.URL.Query()
	if q.Has("standby") || q.Has("revision") {
		if ev.Standby != "" || ev.Revision != 0 || q.Get("standby") != "check" || len(q["revision"]) != 1 || len(q["standby"]) != 1 {
			return false
		}
		n, err := strconv.ParseInt(q.Get("revision"), 10, 64)
		if err != nil {
			return false
		}
		ev.Standby, ev.Revision = "check", n
	}
	if ev.Standby == "" && ev.Revision == 0 {
		ev.Standby = "check"
		return true
	}
	return ev.Revision > 0 && (ev.Standby == "enter" || ev.Standby == "check" || ev.Standby == "stop")
}

// Caller holds hub.mu, including across WSS attach. A retry of the same declaration
// can observe pending work but cannot extend evidence. Persist inactive revisions
// so delayed packets cannot resurrect standby after stop, reconnect, or restart.
func (s *store) standbyEvent(id, mode string, revision int64, now time.Time) (bool, error) {
	seen := int64(0)
	if mode == "enter" || mode == "check" {
		seen = now.Unix()
	}
	if revision == 0 {
		// A real legacy connection enables old-style checks after a downgrade.
		// Preserve the numeric fence against delayed packets from the newer build.
		result, err := s.db.Exec(`INSERT INTO device_standby(device,revision,mode,seen_at,changed_ns) VALUES(?,0,'legacy',?,?)
			ON CONFLICT(device) DO UPDATE SET mode='legacy',seen_at=excluded.seen_at,changed_ns=excluded.changed_ns
			WHERE ?='connected' OR (device_standby.mode='legacy' AND device_standby.changed_ns<=excluded.changed_ns)`, id, seen, now.UnixNano(), mode)
		if err != nil {
			return false, err
		}
		n, err := result.RowsAffected()
		return n != 0, err
	}
	result, err := s.db.Exec(`INSERT INTO device_standby(device,revision,mode,seen_at,changed_ns) VALUES(?,?,?,?,?)
		ON CONFLICT(device) DO UPDATE SET revision=excluded.revision,mode=excluded.mode,seen_at=excluded.seen_at,changed_ns=excluded.changed_ns
		WHERE device_standby.revision<excluded.revision`, id, revision, mode, seen, now.UnixNano())
	if err != nil {
		return false, err
	}
	changed, err := result.RowsAffected()
	if err != nil || changed != 0 {
		return changed != 0, err
	}
	var same bool
	err = s.db.QueryRow("SELECT revision=? AND mode=? FROM device_standby WHERE device=?", revision, mode, id).Scan(&same)
	return same, err
}

// setWake 在同一事务验证授权并修改这一浏览器的请求。返回零表示已经取消。
func (s *store) setWake(owner []byte, device string, cancel bool, now time.Time) (int64, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	var grantExpires int64
	if err = tx.QueryRow("SELECT exp FROM grants WHERE browser=? AND device=? AND exp>?", owner, device, now.Unix()).Scan(&grantExpires); err != nil {
		return 0, err
	}
	var expires int64
	if cancel {
		_, err = tx.Exec("DELETE FROM wake_requests WHERE browser=? AND device=?", owner, device)
	} else {
		err = tx.QueryRow(`INSERT INTO wake_requests(browser,device,exp) VALUES (?,?,?)
			ON CONFLICT(browser,device) DO UPDATE SET exp=CASE
				WHEN wake_requests.exp>? THEN min(wake_requests.exp,excluded.exp) ELSE excluded.exp END
			RETURNING exp`, owner, device, min(grantExpires, now.Add(wakeLifetime).Unix()), now.Unix()).Scan(&expires)
	}
	if err != nil {
		return 0, err
	}
	return expires, tx.Commit()
}

// pendingWake 只查看设备是否仍有有效请求。设备收到响应后可能断网，成功接通信令才确认。
func (s *store) pendingWake(device string, now time.Time) (bool, error) {
	var pending bool
	err := s.db.QueryRow(`SELECT EXISTS(SELECT 1 FROM wake_requests w JOIN grants g
		ON g.device=w.device AND g.browser=w.browser WHERE w.device=? AND w.exp>? AND g.exp>?)`,
		device, now.Unix(), now.Unix()).Scan(&pending)
	return pending, err
}

// completeWake 原子取出仍有有效配对的请求方。只有设备完成鉴权上线才执行，防止重复通知。
func (s *store) completeWake(device string, now time.Time) ([][]byte, error) {
	rows, err := s.db.Query(`DELETE FROM wake_requests WHERE device=? AND exp>?
		AND EXISTS(SELECT 1 FROM grants g WHERE g.browser=wake_requests.browser AND g.device=wake_requests.device AND g.exp>?)
		RETURNING browser`, device, now.Unix(), now.Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var owners [][]byte
	for rows.Next() {
		var owner []byte
		if err = rows.Scan(&owner); err != nil {
			return nil, err
		}
		owners = append(owners, owner)
	}
	return owners, rows.Err()
}

// wakeRequest 接收同源配对浏览器的一次登记或取消，返回原有或新申请的过期时间。
func (a *app) wakeRequest(w http.ResponseWriter, r *http.Request) {
	token := browser(r)
	if token == "" {
		fault(w, http.StatusUnauthorized, "unpaired")
		return
	}
	var input struct {
		DeviceID string `json:"deviceId"`
		Cancel   bool   `json:"cancel"`
	}
	if !body(r, w, &input) {
		return
	}
	if input.DeviceID == "" {
		fault(w, http.StatusBadRequest, "invalid_request")
		return
	}
	// 列表快照与点击之间手机可能已经上线。与 WSS attach 共用临界区，避免遗留登记。
	a.hub.mu.Lock()
	online := a.hub.devices[input.DeviceID] != nil
	expires, err := a.store.setWake(digest(token), input.DeviceID, input.Cancel || online, time.Now())
	a.hub.mu.Unlock()
	if errors.Is(err, sql.ErrNoRows) {
		fault(w, http.StatusForbidden, "forbidden")
		return
	}
	if err != nil {
		fault(w, http.StatusInternalServerError, "storage_error")
		return
	}
	out := message{"pending": expires != 0}
	if expires != 0 {
		out["expiresAt"] = expires
	}
	respond(w, http.StatusOK, out)
}

// deviceWakeCheck 分别提示远控登记和待领自动化命令。仅有自动化工作时无需开启远控窗口。
func (a *app) deviceWakeCheck(w http.ResponseWriter, r *http.Request) {
	received := time.Now()
	id, err := a.store.device(bearer(r))
	if errors.Is(err, sql.ErrNoRows) {
		fault(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	if err != nil {
		fault(w, http.StatusInternalServerError, "storage_error")
		return
	}
	var input standbyEvent
	if !body(r, w, &input) {
		return
	}
	if !input.parse(r) {
		fault(w, http.StatusBadRequest, "invalid_request")
		return
	}
	// 长期只作检查的安装仍在使用，沿用设备信令的限频活跃时间更新。
	if err = a.store.touch(id); err != nil {
		fault(w, http.StatusInternalServerError, "storage_error")
		return
	}
	pending, automationPending, err := a.hub.standbyCheck(id, input, received)
	if err != nil {
		fault(w, http.StatusInternalServerError, "storage_error")
		return
	}
	respond(w, http.StatusOK, message{"pending": pending, "automationPending": automationPending})
}

// standbyCheck 在原有待机代次校验通过后读取两类提示。过期消息不得清除命令或触发同步。
func (h *hub) standbyCheck(id string, input standbyEvent, received time.Time) (bool, bool, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	online := h.devices[id]
	if input.Revision == 0 && online != nil {
		return false, false, nil
	}
	current, err := h.store.standbyEvent(id, input.Standby, input.Revision, received)
	if err != nil || !current {
		return false, false, err
	}
	if online != nil && input.Revision > online.standbyRevision {
		// Enter/stop may arrive just before the retiring socket's close frame.
		// Never advertise or notify on that older connection again.
		if s := online.session; s != nil {
			h.endAt(s, "peer_disconnected", online.observed("phone", "device_"+input.Standby, 0))
		}
		delete(h.devices, id)
		online.close()
	}
	if input.Standby == "stop" {
		return false, false, h.store.disableAutomation(id)
	}
	now := time.Now()
	pending, err := h.store.pendingWake(id, now)
	if err != nil {
		return false, false, err
	}
	automation, err := h.store.pendingAutomation(id, now)
	return pending, automation, err
}
