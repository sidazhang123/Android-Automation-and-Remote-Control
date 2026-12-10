package main

import (
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

func TestAutomaticEnrollAndGroupedCode(t *testing.T) {
	f := setup(t)
	f.a.cfg.enrollment = ""
	k := secret(32)
	body := message{"name": "same display name", "installationKey": k}
	n, first, _ := f.request("/api/device/enroll", "", "", body)
	if n != 200 {
		t.Fatal(first)
	}
	id := first["deviceId"].(string)
	token := first["deviceToken"].(string)
	n, retry, _ := f.request("/api/device/enroll", "", "", body)
	if n != 200 || retry["deviceId"] != id || retry["deviceToken"] != token {
		t.Fatal("retry changed identity")
	}
	n, other, _ := f.request("/api/device/enroll", "", "", message{"name": "same display name", "installationKey": secret(32)})
	if n != 200 || other["deviceId"] == id || other["deviceToken"] == token {
		t.Fatal("device isolation")
	}
	n, _, _ = f.request("/api/device/register", "", "", message{"name": "legacy", "enrollmentToken": ""})
	if n != 403 {
		t.Fatal("empty legacy enrollment accepted")
	}
	unpairedPhone := f.ws(token, "")
	send(t, unpairedPhone, message{"type": "relay", "sessionId": "no-session"})
	if recv(t, unpairedPhone, "error")["code"] != "invalid_session" {
		t.Fatal("unpaired relay")
	}
	n, code, _ := f.request("/api/device/pairing", token, "", message{})
	if n != 200 {
		t.Fatal(code)
	}
	pin := code["code"].(string)
	if !regexp.MustCompile("^[0-9]{8}$").MatchString(pin) {
		t.Fatal("expected eight digits")
	}
	spaced := pin[:2] + " " + pin[2:4] + "-" + pin[4:]
	n, result, cookie := f.request("/api/pair", "", "", message{"code": spaced})
	if n != 200 || result["deviceId"] != id || cookie == "" {
		t.Fatal("pair failed")
	}
	n, _, _ = f.request("/api/pair", "", "", message{"code": pin})
	if n != 403 {
		t.Fatal("code reused")
	}
	n, devices, _ := f.request("/api/devices", "", cookie, nil)
	list := devices["devices"].([]any)
	if n != 200 || len(list) != 1 || list[0].(map[string]any)["id"] != id {
		t.Fatal("browser saw another enrollment")
	}
}

func TestEnrollmentLimitsAndPrivateStorage(t *testing.T) {
	f := setup(t)
	if n, _, _ := f.request("/api/device/enroll", "", "", message{"name": "invalid", "installationKey": "a"}); n != 400 {
		t.Fatal(n)
	}
	for i := 0; i < 7; i++ {
		n, _, _ := f.request("/api/device/enroll", "", "", message{"name": "n", "installationKey": secret(32)})
		if n != 200 {
			t.Fatal(n)
		}
	}
	if n, _, _ := f.request("/api/device/enroll", "", "", message{"name": "n", "installationKey": secret(32)}); n != 429 {
		t.Fatal("enroll abuse not blocked")
	}
	for i := 0; i < 8; i++ {
		if n, _, _ := f.request("/api/pair", "", "", message{"code": "00000000"}); n != 403 {
			t.Fatal(n)
		}
	}
	if n, _, _ := f.request("/api/pair", "", "", message{"code": "00000000"}); n != 429 {
		t.Fatal("pair guessing not blocked")
	}
}

func TestAutomaticPruningAndConcurrentRecovery(t *testing.T) {
	path := filepath.Join(t.TempDir(), "db")
	s, e := openStore(path)
	if e != nil {
		t.Fatal(e)
	}
	keyString := secret(32)
	key, _ := base64.RawURLEncoding.DecodeString(keyString)
	type result struct {
		id, token string
		err       error
	}
	out := make(chan result, 12)
	for i := 0; i < 12; i++ {
		go func() { id, tok, e := s.enroll("one", key); out <- result{id, tok, e} }()
	}
	first := <-out
	if first.err != nil {
		t.Fatal(first.err)
	}
	for i := 1; i < 12; i++ {
		r := <-out
		if r.err != nil || r.id != first.id || r.token != first.token {
			t.Fatal("non-idempotent")
		}
	}
	if _, e := s.db.Exec("UPDATE auto_installs SET last_seen=0"); e != nil {
		t.Fatal(e)
	}
	if e = s.prune(time.Now()); e != nil {
		t.Fatal(e)
	}
	if _, e = s.device(first.token); !errors.Is(e, sql.ErrNoRows) {
		t.Fatal("orphan survived")
	}
	id, token, e := s.enroll("recover", key)
	if e != nil || id != first.id || token != first.token {
		t.Fatal("could not recover")
	}
	code, _, e := s.pairing(id)
	if e != nil {
		t.Fatal(e)
	}
	owner, _, e := s.pair(code, "")
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.db.Exec("UPDATE auto_installs SET last_seen=0"); e != nil {
		t.Fatal(e)
	}
	if e = s.prune(time.Now()); e != nil || !s.grant(digest(owner), id) {
		t.Fatal("paired device lost")
	}
	if e = s.revoke(id); e != nil {
		t.Fatal(e)
	}
	if e = s.prune(time.Now()); e != nil {
		t.Fatal(e)
	}
	if _, e = s.device(token); e != nil {
		t.Fatal("previously paired device lost")
	}
	if _, e = s.db.Exec("UPDATE auto_installs SET last_seen=?", time.Now().Add(-inactiveTTL-time.Hour).Unix()); e != nil {
		t.Fatal(e)
	}
	if e = s.prune(time.Now()); e != nil {
		t.Fatal(e)
	}
	if _, e = s.device(token); !errors.Is(e, sql.ErrNoRows) {
		t.Fatal("expired inactive device survived without any grant")
	}
	s.db.Close()
	b, e := os.ReadFile(path)
	if e != nil {
		t.Fatal(e)
	}
	if strings.Contains(string(b), keyString) || strings.Contains(string(b), string(key)) || strings.Contains(string(b), token) || strings.Contains(string(b), owner) {
		t.Fatal("plaintext credential written")
	}
	s, e = openStore(path)
	if e != nil {
		t.Fatal(e)
	}
	defer s.db.Close()
	id2, token2, e := s.enroll("after restart", key)
	if e != nil || id2 != id || token2 != token {
		t.Fatal("restart changed credentials")
	}
}

func TestLegacyDatabaseMigration(t *testing.T) {
	path := filepath.Join(t.TempDir(), "legacy.sqlite")
	db, e := sql.Open("sqlite", path)
	if e != nil {
		t.Fatal(e)
	}
	_, e = db.Exec(`CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT NOT NULL,token BLOB UNIQUE NOT NULL);
CREATE TABLE pairing(code BLOB PRIMARY KEY,device TEXT UNIQUE NOT NULL REFERENCES devices(id),exp INTEGER NOT NULL);
CREATE TABLE grants(browser BLOB NOT NULL,device TEXT NOT NULL REFERENCES devices(id),exp INTEGER NOT NULL,PRIMARY KEY(browser,device))`)
	if e != nil {
		t.Fatal(e)
	}
	legacyToken, legacyOwner := secret(32), secret(32)
	exp := time.Now().Add(time.Minute).Unix()
	if _, e = db.Exec("INSERT INTO devices VALUES('old','old',?)", digest(legacyToken)); e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec("INSERT INTO grants VALUES(?,'old',?)", digest(legacyOwner), exp); e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec("INSERT INTO pairing VALUES(?,'old',?)", digest("ABCD2345QWERT"), exp); e != nil {
		t.Fatal(e)
	}
	db.Close()
	s, e := openStore(path)
	if e != nil {
		t.Fatal(e)
	}
	defer s.db.Close()
	if id, e := s.device(legacyToken); e != nil || id != "old" || !s.grant(digest(legacyOwner), "old") {
		t.Fatal("old credentials/grants lost")
	}
	if _, id, e := s.pair("abcd2345qwert", ""); e != nil || id != "old" {
		t.Fatal("unexpired legacy code failed")
	}
	if _, e = s.db.Exec("INSERT INTO pairing VALUES(?,'old',?)", digest("00123456"), exp); e != nil {
		t.Fatal(e)
	}
	if _, _, e = s.pair("0012-3456", ""); e != nil {
		t.Fatal("leading zero")
	}
}

func TestPendingCapPreservesExistingDevices(t *testing.T) {
	f := setup(t)
	s := f.a.store
	var firstKey [32]byte
	for i := 0; i < maxPendingInstalls; i++ {
		k := sha256.Sum256([]byte(secret(32)))
		if i == 0 {
			firstKey = k
		}
		if _, _, e := s.enroll("test", k[:]); e != nil {
			t.Fatal(e)
		}
	}
	extra := sha256.Sum256([]byte("extra"))
	if _, _, e := s.enroll("extra", extra[:]); !errors.Is(e, errCapacity) {
		t.Fatal("pending cap ignored")
	}
	if _, _, e := s.enroll("original", firstKey[:]); e != nil {
		t.Fatal("retry at capacity rejected")
	}
}

func TestGlobalGuessLimitAcrossDifferentAddresses(t *testing.T) {
	f := setup(t)
	h := f.a.handler()
	for i := 1; i <= 41; i++ {
		req := httptest.NewRequest("POST", f.srv.URL+"/api/pair", strings.NewReader(`{"code":"00000000"}`))
		req.Header.Set("Origin", f.srv.URL)
		req.RemoteAddr = fmt.Sprintf("192.0.2.%d:3000", i)
		resp := httptest.NewRecorder()
		h.ServeHTTP(resp, req)
		if i <= 40 && resp.Code != 403 {
			t.Fatalf("attempt %d returned %d", i, resp.Code)
		}
		if i == 41 && (resp.Code != 429 || resp.Header().Get("Retry-After") == "") {
			t.Fatal("global guess limit not enforced")
		}
	}
}
