// 自动化持久层。目录归设备所有，待领命令从属于对应的配对授权，图文由事件级联清理。
package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"time"
)

// initAutomation 增量建立队列和日志。沿用现有设备与授权主键，旧数据库无需重建。
func (s *store) initAutomation() error {
	_, err := s.db.Exec(`
CREATE TABLE IF NOT EXISTS automation_profiles (
 device TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE, enabled INTEGER NOT NULL, modules TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS automation_commands (
 device TEXT NOT NULL, id TEXT NOT NULL, browser BLOB NOT NULL, action TEXT NOT NULL,
 module TEXT NOT NULL, run TEXT NOT NULL, created INTEGER NOT NULL, expires INTEGER NOT NULL,
 claimed INTEGER NOT NULL DEFAULT 0, done INTEGER NOT NULL DEFAULT 0,
 PRIMARY KEY(device,id), FOREIGN KEY(browser,device) REFERENCES grants(browser,device) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS automation_pending ON automation_commands(device,done,expires);
CREATE INDEX IF NOT EXISTS automation_expire_commands ON automation_commands(created);
CREATE TABLE IF NOT EXISTS automation_runs (
 device TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE, run TEXT NOT NULL, module TEXT NOT NULL,
 source TEXT NOT NULL, seq INTEGER NOT NULL, state TEXT NOT NULL, at INTEGER NOT NULL, expires INTEGER NOT NULL,
 start_seq INTEGER NOT NULL DEFAULT 0, start_at INTEGER NOT NULL DEFAULT 0,
 PRIMARY KEY(device,run)
);
CREATE INDEX IF NOT EXISTS automation_last_run ON automation_runs(device,at DESC);
CREATE INDEX IF NOT EXISTS automation_expire_runs ON automation_runs(expires);
CREATE TABLE IF NOT EXISTS automation_events (
 device TEXT NOT NULL, run TEXT NOT NULL, seq INTEGER NOT NULL, at INTEGER NOT NULL, state TEXT NOT NULL,
 text TEXT NOT NULL, progress INTEGER NOT NULL, expires INTEGER NOT NULL,
 PRIMARY KEY(device,run,seq), FOREIGN KEY(device,run) REFERENCES automation_runs(device,run) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS automation_expire_events ON automation_events(expires);
CREATE TABLE IF NOT EXISTS automation_images (
 id TEXT PRIMARY KEY, device TEXT NOT NULL, run TEXT NOT NULL, seq INTEGER NOT NULL, expires INTEGER NOT NULL,
 size INTEGER NOT NULL, data BLOB NOT NULL, UNIQUE(device,run,seq),
 FOREIGN KEY(device,run,seq) REFERENCES automation_events(device,run,seq) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS automation_image_budget ON automation_images(expires DESC,size);
CREATE INDEX IF NOT EXISTS automation_device_images ON automation_images(device,expires DESC,size);`)
	return err
}

// pruneAutomation 启动和周期清理已过期数据。所有读取都独立校验过期时间，无需等待清理任务。
func pruneAutomation(tx *sql.Tx, now time.Time) error {
	if _, err := tx.Exec("DELETE FROM automation_commands WHERE created<=?", now.Add(-automationTTL).UnixMilli()); err != nil {
		return err
	}
	if _, err := tx.Exec("DELETE FROM automation_events WHERE expires<=?", now.UnixMilli()); err != nil {
		return err
	}
	_, err := tx.Exec("DELETE FROM automation_runs WHERE expires<=?", now.UnixMilli())
	return err
}

// disableAutomation 停用设备时撤去目录可用标记，保留命令编号以便迟到的浏览器重试不会重新入队。
func (s *store) disableAutomation(device string) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.Exec("UPDATE automation_profiles SET enabled=0 WHERE device=?", device); err != nil {
		return err
	}
	if _, err = tx.Exec("UPDATE automation_commands SET done=1 WHERE device=? AND done=0", device); err != nil {
		return err
	}
	return tx.Commit()
}

// 同步、查询、待机检查使用同一授权过滤条件。已领取未确认的命令仍可补领，但不会延长原有效期。
const validAutomationOrders = ` FROM automation_commands c JOIN grants g ON g.device=c.device AND g.browser=c.browser
 WHERE c.device=? AND c.done=0 AND c.expires>? AND g.exp>?`

// pendingAutomation 返回待领提示，不改变领取状态，也不消费已登记的远控唤醒。
func (s *store) pendingAutomation(device string, now time.Time) (bool, error) {
	var pending bool
	err := s.db.QueryRow("SELECT EXISTS(SELECT 1"+validAutomationOrders+")", device, now.UnixMilli(), now.Unix()).Scan(&pending)
	return pending, err
}

// automationOrders 读取当前有效命令，按入队顺序返回，保证一个启动和随后的停止能在同批次处理。
func automationOrders(tx *sql.Tx, device string, now time.Time) ([]automationQueued, error) {
	rows, err := tx.Query(`SELECT c.id,c.action,c.module,c.run,c.created,c.expires,c.claimed`+validAutomationOrders+` ORDER BY c.rowid`, device, now.UnixMilli(), now.Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []automationQueued{}
	for rows.Next() {
		var c automationQueued
		if err = rows.Scan(&c.ID, &c.Action, &c.ModuleID, &c.RunID, &c.CreatedAt, &c.ExpiresAt, &c.Claimed); err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

// automationProfile 旧版设备尚未声明能力时返回禁用和空列表。
func automationProfile(tx *sql.Tx, device string) (bool, []automationModule, error) {
	var enabled bool
	var raw string
	err := tx.QueryRow("SELECT enabled,modules FROM automation_profiles WHERE device=?", device).Scan(&enabled, &raw)
	modules := []automationModule{}
	if errors.Is(err, sql.ErrNoRows) {
		return false, modules, nil
	}
	if err == nil {
		err = json.Unmarshal([]byte(raw), &modules)
	}
	return enabled, modules, err
}

// syncAutomation 在一个短事务内提交目录、回执和图文，并标记本次领取。传输失败可原样重试。
func (s *store) syncAutomation(device string, b *automationBatch) ([]automationOrder, error) {
	if b.Modules == nil {
		b.Modules = []automationModule{}
	}
	modules, err := json.Marshal(b.Modules)
	if err != nil {
		return nil, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	now := time.Now()
	var enabled bool
	// 主动停用后的在途同步仍能补交结尾事件，但不能自行重新启用命令。
	err = tx.QueryRow(`INSERT INTO automation_profiles(device,enabled,modules)
 VALUES(?,? AND NOT EXISTS(SELECT 1 FROM device_standby WHERE device=? AND mode='stop'),?)
 ON CONFLICT(device) DO UPDATE SET enabled=excluded.enabled,modules=excluded.modules RETURNING enabled`,
		device, *b.Enabled, device, string(modules)).Scan(&enabled)
	if err != nil {
		return nil, err
	}
	for _, id := range b.Acks {
		if _, err = tx.Exec("UPDATE automation_commands SET done=1 WHERE device=? AND id=? AND claimed=1 AND done=0", device, id); err != nil {
			return nil, err
		}
	}
	if err = saveAutomationEvents(tx, device, b.Events, now); err != nil {
		return nil, err
	}
	orders := []automationOrder{}
	if !enabled {
		if _, err = tx.Exec("UPDATE automation_commands SET done=1 WHERE device=? AND done=0", device); err != nil {
			return nil, err
		}
	} else {
		queue, err := automationOrders(tx, device, now)
		if err != nil {
			return nil, err
		}
		for _, c := range queue {
			if !c.Claimed {
				if _, err = tx.Exec("UPDATE automation_commands SET claimed=1 WHERE device=? AND id=?", device, c.ID); err != nil {
					return nil, err
				}
			}
			orders = append(orders, c.automationOrder)
		}
	}
	return orders, tx.Commit()
}

// enqueueAutomation 先验证授权再去重，最后核验业务条件并持久化。重复提交返回 duplicate，不再触发手机联网。
func (s *store) enqueueAutomation(owner []byte, c automationRequest, online bool) (string, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	now := time.Now()
	var grant int64
	if err = tx.QueryRow("SELECT exp FROM grants WHERE browser=? AND device=? AND exp>?", owner, c.DeviceID, now.Unix()).Scan(&grant); err != nil {
		return "", err
	}
	var same bool
	err = tx.QueryRow(`SELECT browser=? AND action=? AND
 ((action='start' AND module=?) OR (action='stop' AND run=?) OR (action='cancel' AND run=?))
 FROM automation_commands WHERE device=? AND id=?`, owner, c.Action, c.ModuleID, c.RunID, c.CommandID, c.DeviceID, c.ID).Scan(&same)
	if err == nil {
		if !same {
			return "command_conflict", nil
		}
		return "duplicate", nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return "", err
	}
	var n, active int
	err = tx.QueryRow(`SELECT COUNT(*),COUNT(*) FILTER(WHERE done=0 AND expires>?) FROM automation_commands WHERE device=?`, now.UnixMilli(), c.DeviceID).Scan(&n, &active)
	if err != nil {
		return "", err
	}
	// 给取消和停止保留名额。收据仅保留 72 小时，避免重复提交或持续积压耗尽存储。
	if n >= 4096 || (c.Action == "start" && (active >= automationMaxCommands/2 || n >= 4000)) || (c.Action == "stop" && active >= automationMaxCommands) {
		return "queue_full", nil
	}
	switch c.Action {
	case "start":
		if !online {
			var wakeable bool
			err = tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM device_standby WHERE device=? AND seen_at>? AND seen_at<=?)`, c.DeviceID, now.Add(-standbyValidity).Unix(), now.Unix()).Scan(&wakeable)
			if err != nil {
				return "", err
			}
			if !wakeable {
				return "device_offline", nil
			}
		}
		enabled, modules, err := automationProfile(tx, c.DeviceID)
		if err != nil {
			return "", err
		}
		if !enabled {
			return "automation_disabled", nil
		}
		registered := false
		for _, m := range modules {
			if m.ID == c.ModuleID {
				registered = true
				break
			}
		}
		if !registered {
			return "module_unknown", nil
		}
		c.RunID = secret(18)
	case "stop":
		var enabled bool
		err = tx.QueryRow("SELECT EXISTS(SELECT 1 FROM automation_profiles WHERE device=? AND enabled=1)", c.DeviceID).Scan(&enabled)
		if err != nil {
			return "", err
		}
		if !enabled {
			return "automation_disabled", nil
		}
		err = tx.QueryRow(`SELECT module FROM automation_runs WHERE device=? AND run=? AND state IN ('queued','running') AND expires>?`, c.DeviceID, c.RunID, now.UnixMilli()).Scan(&c.ModuleID)
		if errors.Is(err, sql.ErrNoRows) {
			// 已交付的启动可能尚未上报第一条事件，停止仍需绑定同一次运行。
			err = tx.QueryRow(`SELECT c.module`+validAutomationOrders+` AND c.action='start' AND c.claimed=1 AND c.run=?
    AND NOT EXISTS(SELECT 1 FROM automation_runs r WHERE r.device=c.device AND r.run=c.run)`, c.DeviceID, now.UnixMilli(), now.Unix(), c.RunID).Scan(&c.ModuleID)
		}
		if errors.Is(err, sql.ErrNoRows) {
			return "run_not_active", nil
		}
		if err != nil {
			return "", err
		}
	case "cancel":
		result, err := tx.Exec(`UPDATE automation_commands SET done=1 WHERE device=? AND id=? AND done=0 AND claimed=0 AND expires>?
   AND EXISTS(SELECT 1 FROM grants WHERE browser=automation_commands.browser AND device=automation_commands.device AND exp>?)`, c.DeviceID, c.CommandID, now.UnixMilli(), now.Unix())
		if err != nil {
			return "", err
		}
		changed, err := result.RowsAffected()
		if err != nil {
			return "", err
		}
		if changed == 0 {
			return "command_not_pending", nil
		}
		c.RunID = c.CommandID
	}
	expires := min(now.Add(automationCommandTTL).UnixMilli(), grant*1000)
	_, err = tx.Exec(`INSERT INTO automation_commands(device,id,browser,action,module,run,created,expires,done) VALUES(?,?,?,?,?,?,?,?,?)`,
		c.DeviceID, c.ID, owner, c.Action, c.ModuleID, c.RunID, now.UnixMilli(), expires, c.Action == "cancel")
	if err != nil {
		return "", err
	}
	return "", tx.Commit()
}
