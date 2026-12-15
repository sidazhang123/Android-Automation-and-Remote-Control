// 协调器 SQLite 存储。设备、配对授权和对应的自动化数据共享生命周期管理。
package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

type store struct {
	db     *sql.DB
	siteID []byte
}

const maxPendingInstalls = 128
const maxAutomaticInstalls = 1024
const pendingTTL = 24 * time.Hour
const inactiveTTL = 90 * 24 * time.Hour

var errCapacity = errors.New("registration or pairing capacity reached")

func secret(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic("secure randomness unavailable")
	}
	return base64.RawURLEncoding.EncodeToString(b)
}
func digest(token string) []byte { h := sha256.Sum256([]byte(token)); return h[:] }
func openStore(path string) (*store, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return nil, err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err = f.Close(); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`PRAGMA foreign_keys=ON; PRAGMA busy_timeout=5000;
CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, name TEXT NOT NULL, token BLOB UNIQUE NOT NULL);
CREATE TABLE IF NOT EXISTS pairing (code BLOB PRIMARY KEY, device TEXT UNIQUE NOT NULL REFERENCES devices(id), exp INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS grants (browser BLOB NOT NULL, device TEXT NOT NULL REFERENCES devices(id), exp INTEGER NOT NULL, PRIMARY KEY(browser,device));
CREATE TABLE IF NOT EXISTS wake_requests (
  browser BLOB NOT NULL, device TEXT NOT NULL, exp INTEGER NOT NULL,
  PRIMARY KEY(browser,device), FOREIGN KEY(browser,device) REFERENCES grants(browser,device) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS wake_by_device ON wake_requests(device,exp);
CREATE TABLE IF NOT EXISTS device_standby (
  device TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
  revision INTEGER NOT NULL, mode TEXT NOT NULL, seen_at INTEGER NOT NULL, changed_ns INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS device_battery (
  device TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
  percent INTEGER NOT NULL CHECK(percent BETWEEN 0 AND 100), reported_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS server_meta (key TEXT PRIMARY KEY, value BLOB NOT NULL);
INSERT OR IGNORE INTO server_meta(key,value) VALUES('site_id',randomblob(32));
CREATE TABLE IF NOT EXISTS auto_installs (device TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE, last_seen INTEGER NOT NULL, paired INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS auto_idle ON auto_installs(paired,last_seen);`)
	if err != nil {
		db.Close()
		return nil, err
	}
	s := &store{db: db}
	if err = s.initAutomation(); err != nil {
		db.Close()
		return nil, err
	}
	if err = s.initWakePush(); err != nil {
		db.Close()
		return nil, err
	}
	if err = db.QueryRow("SELECT value FROM server_meta WHERE key='site_id'").Scan(&s.siteID); err != nil {
		db.Close()
		return nil, err
	}
	if err = s.prune(time.Now()); err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

// Independent labels bind recovery credentials to this installation and this database.
// The installation key never needs to be written to durable storage on the server.
func (s *store) derive(key []byte, label string) []byte {
	h := hmac.New(sha256.New, key)
	h.Write([]byte("device-enrollment-v1/" + label + "/"))
	h.Write(s.siteID)
	return h.Sum(nil)
}
func pruneTx(tx *sql.Tx, now time.Time) error {
	if err := pruneAutomation(tx, now); err != nil {
		return err
	}
	if _, e := tx.Exec("DELETE FROM wake_requests WHERE exp<=?", now.Unix()); e != nil {
		return e
	}
	if _, e := tx.Exec("DELETE FROM pairing WHERE exp<=?", now.Unix()); e != nil {
		return e
	}
	if _, e := tx.Exec("DELETE FROM grants WHERE exp<=?", now.Unix()); e != nil {
		return e
	}
	if _, e := tx.Exec("DELETE FROM wake_push_subscriptions WHERE NOT EXISTS (SELECT 1 FROM grants WHERE grants.browser=wake_push_subscriptions.browser)"); e != nil {
		return e
	}
	_, e := tx.Exec(`DELETE FROM devices WHERE id IN (
		SELECT i.device FROM auto_installs i WHERE ((i.paired=0 AND i.last_seen<=?) OR (i.paired=1 AND i.last_seen<=?))
		AND NOT EXISTS(SELECT 1 FROM grants g WHERE g.device=i.device)
		AND NOT EXISTS(SELECT 1 FROM pairing p WHERE p.device=i.device))`, now.Add(-pendingTTL).Unix(), now.Add(-inactiveTTL).Unix())
	return e
}
func (s *store) prune(now time.Time) error {
	tx, e := s.db.Begin()
	if e != nil {
		return e
	}
	defer tx.Rollback()
	if e = pruneTx(tx, now); e != nil {
		return e
	}
	return tx.Commit()
}
func (s *store) touch(id string) error {
	_, e := s.db.Exec("UPDATE auto_installs SET last_seen=? WHERE device=? AND last_seen<?", time.Now().Unix(), id, time.Now().Add(-time.Hour).Unix())
	return e
}
func (s *store) enroll(name string, key []byte) (string, string, error) {
	id := base64.RawURLEncoding.EncodeToString(s.derive(key, "id")[:15])
	token := base64.RawURLEncoding.EncodeToString(s.derive(key, "token"))
	tx, e := s.db.Begin()
	if e != nil {
		return "", "", e
	}
	defer tx.Rollback()
	var tokenHash []byte
	e = tx.QueryRow("SELECT token FROM devices WHERE id=?", id).Scan(&tokenHash)
	switch {
	case e == nil:
		if !hmac.Equal(tokenHash, digest(token)) {
			return "", "", errors.New("device identifier collision")
		}
		if _, e = tx.Exec("UPDATE auto_installs SET last_seen=? WHERE device=?", time.Now().Unix(), id); e != nil {
			return "", "", e
		}
	case errors.Is(e, sql.ErrNoRows):
		now := time.Now()
		if e = pruneTx(tx, now); e != nil {
			return "", "", e
		}
		var total, pending int
		if e = tx.QueryRow("SELECT COUNT(*),COUNT(CASE WHEN paired=0 THEN 1 END) FROM auto_installs").Scan(&total, &pending); e != nil {
			return "", "", e
		}
		if pending >= maxPendingInstalls || total >= maxAutomaticInstalls {
			return "", "", errCapacity
		}
		if _, e = tx.Exec("INSERT INTO devices VALUES(?,?,?)", id, name, digest(token)); e != nil {
			return "", "", e
		}
		if _, e = tx.Exec("INSERT INTO auto_installs(device,last_seen) VALUES(?,?)", id, now.Unix()); e != nil {
			return "", "", e
		}
	default:
		return "", "", e
	}
	return id, token, tx.Commit()
}
func (s *store) register(name string) (string, string, error) {
	id, token := secret(15), secret(32)
	_, err := s.db.Exec("INSERT INTO devices VALUES(?,?,?)", id, name, digest(token))
	return id, token, err
}
func (s *store) device(token string) (string, error) {
	var id string
	err := s.db.QueryRow("SELECT id FROM devices WHERE token=?", digest(token)).Scan(&id)
	return id, err
}
func (s *store) pairing(id string) (string, int64, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", 0, err
	}
	defer tx.Rollback()
	now := time.Now().Unix()
	if _, err = tx.Exec("DELETE FROM pairing WHERE exp<=? OR device=?", now, id); err != nil {
		return "", 0, err
	}
	var count int
	if err = tx.QueryRow("SELECT COUNT(*) FROM pairing").Scan(&count); err != nil {
		return "", 0, err
	}
	if count >= 32 {
		return "", 0, errCapacity
	}
	exp := time.Now().Add(2 * time.Minute).Unix()
	for i := 0; i < 8; i++ {
		n, e := rand.Int(rand.Reader, big.NewInt(100000000))
		if e != nil {
			return "", 0, e
		}
		code := fmt.Sprintf("%08d", n.Int64())
		res, e := tx.Exec("INSERT INTO pairing(code,device,exp) VALUES(?,?,?) ON CONFLICT(code) DO NOTHING", digest(code), id, exp)
		if e != nil {
			return "", 0, e
		}
		rows, e := res.RowsAffected()
		if e != nil {
			return "", 0, e
		}
		if rows == 0 {
			continue
		}
		if _, e = tx.Exec("UPDATE auto_installs SET last_seen=? WHERE device=?", now, id); e != nil {
			return "", 0, e
		}
		return code, exp, tx.Commit()
	}
	return "", 0, errCapacity
}
func (s *store) pair(code, token string) (string, string, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", "", err
	}
	defer tx.Rollback()
	now := time.Now().Unix()
	var device string
	code = strings.NewReplacer(" ", "", "-", "").Replace(strings.ToUpper(strings.TrimSpace(code)))
	if err = tx.QueryRow("SELECT device FROM pairing WHERE code=? AND exp>?", digest(code), now).Scan(&device); err != nil {
		return "", "", err
	}
	var n int
	if err = tx.QueryRow("SELECT COUNT(*) FROM grants WHERE browser=? AND exp>?", digest(token), now).Scan(&n); err != nil {
		return "", "", err
	}
	if n == 0 {
		token = secret(32)
	}
	if _, err = tx.Exec("DELETE FROM pairing WHERE device=? OR exp<=?", device, now); err != nil {
		return "", "", err
	}
	if _, err = tx.Exec("DELETE FROM grants WHERE exp<=?", now); err != nil {
		return "", "", err
	}
	if err = tx.QueryRow("SELECT COUNT(*) FROM grants WHERE device=? AND browser<>?", device, digest(token)).Scan(&n); err != nil {
		return "", "", err
	}
	if n >= 32 {
		return "", "", errCapacity
	}
	if _, err = tx.Exec("INSERT INTO grants VALUES(?,?,?) ON CONFLICT(browser,device) DO UPDATE SET exp=excluded.exp", digest(token), device, time.Now().Add(30*24*time.Hour).Unix()); err != nil {
		return "", "", err
	}
	if _, err = tx.Exec("UPDATE auto_installs SET paired=1,last_seen=? WHERE device=?", now, device); err != nil {
		return "", "", err
	}
	return token, device, tx.Commit()
}
func (s *store) revoke(id string) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.Exec("DELETE FROM pairing WHERE device=?", id); err != nil {
		return err
	}
	if _, err = tx.Exec("DELETE FROM grants WHERE device=?", id); err != nil {
		return err
	}
	if _, err = tx.Exec("UPDATE auto_installs SET last_seen=? WHERE device=?", time.Now().Unix(), id); err != nil {
		return err
	}
	return tx.Commit()
}

type deviceView struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	Online         bool   `json:"online"`
	Availability   string `json:"availability"`
	StandbySeenAt  int64  `json:"standbySeenAt,omitempty"`
	BatteryPercent *int   `json:"batteryPercent,omitempty"`
	BatteryAt      int64  `json:"batteryAt,omitempty"`
	WakeExpiresAt  int64  `json:"wakeExpiresAt,omitempty"`
}

// list 只返回有效配对设备。电量独立于待机可用性，刚上线时保留原始报告时间，过期后同时省略两个字段。
func (s *store) list(hash []byte) ([]deviceView, error) {
	now := time.Now().Unix()
	cutoff := now - int64(standbyValidity/time.Second)
	rows, err := s.db.Query(`SELECT d.id,d.name,COALESCE(w.exp,0),COALESCE(st.seen_at,0),b.percent,COALESCE(b.reported_at,0) FROM devices d
		JOIN grants g ON g.device=d.id LEFT JOIN wake_requests w ON w.device=d.id AND w.browser=g.browser AND w.exp>?
		LEFT JOIN device_standby st ON st.device=d.id AND st.seen_at>? AND st.seen_at<=?
		LEFT JOIN device_battery b ON b.device=d.id AND b.reported_at>? AND b.reported_at<=?
		WHERE g.browser=? AND g.exp>? ORDER BY name,id`, now, cutoff, now, cutoff, now, hash, now)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []deviceView{}
	for rows.Next() {
		var d deviceView
		if err = rows.Scan(&d.ID, &d.Name, &d.WakeExpiresAt, &d.StandbySeenAt, &d.BatteryPercent, &d.BatteryAt); err != nil {
			return nil, err
		}
		d.Availability = "offline"
		if d.StandbySeenAt != 0 {
			d.Availability = "wakeable"
		}
		out = append(out, d)
	}
	return out, rows.Err()
}
func (s *store) grant(hash []byte, id string) bool {
	var n int
	return s.db.QueryRow("SELECT 1 FROM grants WHERE browser=? AND device=? AND exp>?", hash, id, time.Now().Unix()).Scan(&n) == nil
}
