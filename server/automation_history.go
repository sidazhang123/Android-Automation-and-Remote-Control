// 自动化运行历史。事件序号只需递增，允许离线补报、交叉到达和重试。截图不随列表或明细 JSON 下发。
package main

import (
	"database/sql"
	"errors"
	"time"
)

const (
	automationDeviceImageBytes = 32 << 20
	automationServerImageBytes = 256 << 20
)

// saveAutomationEvents 保留最近的历史和所有活跃任务。每轮最多 512 条，过期补报直接确认，避免堵塞待发箱。
func saveAutomationEvents(tx *sql.Tx, device string, events []automationReport, now time.Time) error {
	if len(events) == 0 {
		return nil
	}
	changed := map[string]bool{}
	images := false
	for _, e := range events {
		if e.At <= now.Add(-automationTTL).UnixMilli() {
			continue
		}
		inserted, err := saveAutomationEvent(tx, device, e, now)
		if err != nil {
			return err
		}
		if inserted {
			changed[e.RunID] = true
			images = images || len(e.Image) > 0
		}
	}
	if len(changed) == 0 {
		return nil
	}
	for run := range changed {
		if _, err := tx.Exec(`DELETE FROM automation_events WHERE device=? AND run=? AND seq<=(SELECT seq
    FROM automation_events WHERE device=? AND run=? ORDER BY seq DESC LIMIT 1 OFFSET 512)`, device, run, device, run); err != nil {
			return err
		}
	}
	// 单台设备最多保留 100 个结束实例。活跃队列另设防滥用上限，避免未结束的报告无限积压。
	for _, filter := range []string{"state NOT IN ('queued','running')", "state IN ('queued','running')"} {
		if _, err := tx.Exec(`DELETE FROM automation_runs WHERE rowid IN (SELECT rowid FROM automation_runs
   WHERE device=? AND `+filter+` ORDER BY at DESC,seq DESC LIMIT -1 OFFSET 100)`, device); err != nil {
			return err
		}
	}
	if images {
		return trimAutomationImages(tx, device)
	}
	return nil
}

// saveAutomationEvent 按设备、实例和序号幂等插入。晚到的进度只补全明细，禁止把已结束的运行恢复为进行中。
func saveAutomationEvent(tx *sql.Tx, device string, e automationReport, now time.Time) (bool, error) {
	var seq int64
	var state, module, source string
	err := tx.QueryRow("SELECT seq,state,module,source FROM automation_runs WHERE device=? AND run=?", device, e.RunID).Scan(&seq, &state, &module, &source)
	expires := min(now.UnixMilli(), e.At) + automationTTL.Milliseconds()
	switch {
	case errors.Is(err, sql.ErrNoRows):
		_, err = tx.Exec(`INSERT INTO automation_runs(device,run,module,source,seq,state,at,expires) VALUES(?,?,?,?,?,?,?,?)`,
			device, e.RunID, e.ModuleID, e.Source, e.Seq, e.State, e.At, expires)
	case err != nil:
		return false, err
	case module != e.ModuleID || source != e.Source || seq == e.Seq:
		return false, nil
	case e.Seq > seq:
		if (state != "queued" && state != "running" && e.State != state) || (state == "running" && e.State == "queued") {
			return false, nil
		}
		_, err = tx.Exec("UPDATE automation_runs SET seq=?,state=?,at=?,expires=? WHERE device=? AND run=?", e.Seq, e.State, e.At, expires, device, e.RunID)
	}
	if err != nil {
		return false, err
	}
	result, err := tx.Exec(`INSERT INTO automation_events(device,run,seq,at,state,text,progress,expires)
  VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(device,run,seq) DO NOTHING`, device, e.RunID, e.Seq, e.At, e.State, e.Text, e.Progress, expires)
	if err != nil {
		return false, err
	}
	n, err := result.RowsAffected()
	if err != nil || n == 0 {
		return false, err
	}
	// 独立记住首次运行的序号和时刻，避免历史裁剪或晚到的 queued 把等待时间算进执行耗时。
	if e.State == "running" {
		if _, err = tx.Exec(`UPDATE automation_runs SET start_seq=?,start_at=? WHERE device=? AND run=? AND (start_seq=0 OR start_seq>?)`,
			e.Seq, e.At, device, e.RunID, e.Seq); err != nil {
			return false, err
		}
	}
	if len(e.Image) > 0 {
		_, err = tx.Exec(`INSERT INTO automation_images(id,device,run,seq,expires,size,data) VALUES(?,?,?,?,?,?,?)`,
			secret(18), device, e.RunID, e.Seq, expires, len(e.Image), e.Image)
	}
	return true, err
}

// trimAutomationImages 只扫描大小索引，超预算按过期顺序移除较早的图片，文字说明和运行状态保留。
func trimAutomationImages(tx *sql.Tx, device string) error {
	for _, limit := range []struct {
		where string
		args  []any
	}{
		{"WHERE device=?", []any{device, automationDeviceImageBytes}},
		{"", []any{automationServerImageBytes}},
	} {
		_, err := tx.Exec(`DELETE FROM automation_images WHERE rowid IN
   (SELECT rowid FROM (SELECT rowid,SUM(size) OVER (ORDER BY expires DESC,rowid DESC) AS retained
    FROM automation_images `+limit.where+`) WHERE retained>?)`, limit.args...)
		if err != nil {
			return err
		}
	}
	return nil
}

// automationView 在单一读事务中核对当前配对授权并生成列表或单次运行的明细。网络写入发生在释放事务之后。
func (s *store) automationView(owner []byte, device, run string, live bool) (message, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	now := time.Now()
	var granted int
	if err = tx.QueryRow("SELECT 1 FROM grants WHERE browser=? AND device=? AND exp>?", owner, device, now.Unix()).Scan(&granted); err != nil {
		return nil, err
	}
	if run != "" {
		rows, err := tx.Query(`SELECT r.run,r.module,r.source,e.seq,e.at,e.state,e.text,e.progress,COALESCE(i.id,'')
   FROM automation_runs r JOIN automation_events e ON e.device=r.device AND e.run=r.run
   LEFT JOIN automation_images i ON i.device=e.device AND i.run=e.run AND i.seq=e.seq
   WHERE r.device=? AND r.run=? AND r.expires>? AND e.expires>? ORDER BY e.seq`, device, run, now.UnixMilli(), now.UnixMilli())
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		events := []automationEntry{}
		for rows.Next() {
			var e automationEntry
			if err = rows.Scan(&e.RunID, &e.ModuleID, &e.Source, &e.Seq, &e.At, &e.State, &e.Text, &e.Progress, &e.ImageID); err != nil {
				return nil, err
			}
			events = append(events, e)
		}
		return message{"events": events}, rows.Err()
	}
	enabled, modules, err := automationProfile(tx, device)
	if err != nil {
		return nil, err
	}
	queue, err := automationOrders(tx, device, now)
	if err != nil {
		return nil, err
	}
	query := `SELECT r.run,r.module,r.source,r.seq,r.at,r.state,e.text,e.progress,r.start_at
  FROM automation_runs r JOIN automation_events e ON e.device=r.device AND e.run=r.run AND e.seq=r.seq
  WHERE r.device=?1 AND r.expires>?2`
	if live {
		// 远控画面只需要执行中实例及最新终态，无需从历史表读取其他报告正文。
		query += ` AND (r.state='running' OR r.run=(SELECT run FROM automation_runs WHERE device=?1 AND expires>?2
        AND state NOT IN ('queued','running') ORDER BY at DESC,seq DESC LIMIT 1))`
	}
	rows, err := tx.Query(query+" ORDER BY r.at DESC,r.seq DESC", device, now.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	runs := []automationSummary{}
	for rows.Next() {
		var e automationSummary
		if err = rows.Scan(&e.RunID, &e.ModuleID, &e.Source, &e.Seq, &e.At, &e.State, &e.Text, &e.Progress, &e.StartAt); err != nil {
			return nil, err
		}
		runs = append(runs, e)
	}
	return message{"enabled": enabled, "modules": modules, "commands": queue, "runs": runs}, rows.Err()
}
