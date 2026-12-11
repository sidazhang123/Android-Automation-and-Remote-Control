package main

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const portalTestPassword = "local-test-password"

func portalFixture(t *testing.T) *fixture {
	t.Helper()
	srv := httptest.NewUnstartedServer(nil)
	origin := "https://" + srv.Listener.Addr().String()
	t.Setenv("RC_ORIGIN", origin)
	t.Setenv("RC_PORTAL_PATH", "/new_rc")
	// Fixed test vector for PBKDF2-SHA256, 600000 iterations and a 16-byte zero salt.
	t.Setenv("RC_PORTAL_PASSWORD_HASH", strings.Repeat("00", 16)+":43c6649dcffe813dc097109bef78d4a94b96bc3cb669e33ce711f92b1dc45182")
	t.Setenv("RC_PORTAL_COOKIE_KEY", strings.Repeat("51", 32))
	cfg, err := getConfig()
	if err != nil {
		t.Fatal(err)
	}
	cfg.web = t.TempDir()
	for _, name := range []string{"index.html", "main.mjs"} {
		if err := os.WriteFile(filepath.Join(cfg.web, name), []byte("protected-controller-fixture"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	db, err := openStore(filepath.Join(t.TempDir(), "test.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	a := &app{cfg: cfg, store: db, hub: newHub(db, cfg), rates: map[string]rateWindow{}}
	srv.Config.Handler = a.handler()
	srv.StartTLS()
	t.Cleanup(func() { srv.Close(); db.db.Close() })
	return &fixture{t, srv, a}
}

// Use ordinary request cookies without a jar so each case explicitly selects its role.
func portalRequest(f *fixture, method, path, data, origin string, cookies ...*http.Cookie) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, f.srv.URL+path, strings.NewReader(data))
	if path == "/new_rc/login" {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	} else if method == http.MethodPost {
		req.Header.Set("Content-Type", "application/json")
	}
	if origin != "" {
		req.Header.Set("Origin", origin)
	}
	for _, cookie := range cookies {
		req.AddCookie(cookie)
	}
	out := httptest.NewRecorder()
	f.a.handler().ServeHTTP(out, req)
	return out
}

func validPortalLogin(t *testing.T, f *fixture) *http.Cookie {
	t.Helper()
	start := time.Now().UTC().Truncate(time.Second)
	out := portalRequest(f, http.MethodPost, "/new_rc/login", url.Values{"password": {portalTestPassword}}.Encode(), f.srv.URL)
	if out.Code != http.StatusSeeOther || out.Header().Get("Location") != "/new_rc/" {
		t.Fatalf("sign in: HTTP %d, location %q", out.Code, out.Header().Get("Location"))
	}
	for _, c := range out.Result().Cookies() {
		if c.Name != "rc_portal" {
			continue
		}
		want := start.Add(365 * 24 * time.Hour)
		if c.MaxAge != 365*24*3600 || c.Expires.Before(want) || c.Expires.After(time.Now().Add(365*24*time.Hour)) ||
			c.Path != "/new_rc/" || c.Domain != "" || !c.HttpOnly || !c.Secure || c.SameSite != http.SameSiteLaxMode {
			t.Fatal("incorrect persistence, scope or flags on the portal cookie")
		}
		return c
	}
	t.Fatal("missing portal cookie")
	return nil
}

func TestPortalLoginAndStaticRoutes(t *testing.T) {
	f := portalFixture(t)
	out := portalRequest(f, "GET", "/new_rc", "", "")
	if out.Code != 308 || out.Header().Get("Location") != "/new_rc/" {
		t.Fatalf("entrance returned %d %q", out.Code, out.Header().Get("Location"))
	}
	out = portalRequest(f, "GET", "/new_rc/login", "", "")
	if out.Code != http.StatusSeeOther || out.Header().Get("Location") != "/new_rc/" {
		t.Fatal("opening the login link did not redirect to the form")
	}
	out = portalRequest(f, "GET", "/new_rc/", "", "")
	if out.Code != 200 || !strings.Contains(out.Body.String(), "password") || strings.Contains(out.Body.String(), "protected-controller-fixture") {
		t.Fatal("expected a password form at the public entry")
	}
	if got := out.Result().Header.Get("Referrer-Policy"); got != "same-origin" {
		t.Fatalf("initial login form referrer policy = %q, want same-origin", got)
	}
	for _, tc := range []struct {
		origin, form string
		want         int
	}{
		{f.srv.URL, "password=wrong", 401},
		{"https://unrelated.example", "password=" + portalTestPassword, 403},
		{"null", "password=" + portalTestPassword, 403},
		{"", "password=" + portalTestPassword, 403},
	} {
		resp := portalRequest(f, "POST", "/new_rc/login", tc.form, tc.origin)
		if resp.Code != tc.want || len(resp.Result().Cookies()) != 0 {
			t.Fatalf("invalid login returned %d, expected %d without a cookie", resp.Code, tc.want)
		}
		if resp.Code == http.StatusUnauthorized && resp.Result().Header.Get("Referrer-Policy") != "same-origin" {
			t.Fatal("wrong-password form will lose its origin on retry")
		}
	}
	cookie := validPortalLogin(t, f)
	for _, path := range []string{"/new_rc/", "/new_rc/main.mjs"} {
		resp := portalRequest(f, "GET", path, "", "", cookie)
		if resp.Code != 200 || resp.Body.String() != "protected-controller-fixture" {
			t.Fatalf("remembered login did not grant access to %s: HTTP %d", path, resp.Code)
		}
		if got := resp.Result().Header.Get("Referrer-Policy"); got != "no-referrer" {
			t.Fatalf("authenticated %s referrer policy = %q, want no-referrer", path, got)
		}
	}
	badCookie := *cookie
	badCookie.Value += "damaged"
	if out := portalRequest(f, "GET", "/new_rc/main.mjs", "", "", &badCookie); out.Code != 401 {
		t.Fatalf("invalid session received HTTP %d", out.Code)
	}
	for _, path := range []string{"/main.mjs", "/api/devices", "/api/pair"} {
		method := "GET"
		if path == "/api/pair" {
			method = "POST"
		}
		if resp := portalRequest(f, method, path, "", f.srv.URL, cookie); resp.Code != 404 {
			t.Fatalf("root browser route %s returned %d", path, resp.Code)
		}
	}
}

func TestPortalRemembersLoginUntilServerExpiry(t *testing.T) {
	f := portalFixture(t)
	session := validPortalLogin(t, f)
	req := httptest.NewRequest("GET", f.srv.URL+"/new_rc/", nil)
	req.AddCookie(session)
	// Re-create the configuration as on a real service restart; no in-memory login survives.
	restarted, err := getConfig()
	if err != nil {
		t.Fatal(err)
	}
	if !restarted.portal.authenticated(req, session.Expires.Add(-time.Second)) ||
		restarted.portal.authenticated(req, session.Expires) {
		t.Fatal("remembered login did not enforce its original server-side expiration")
	}
	t.Setenv("RC_PORTAL_COOKIE_KEY", strings.Repeat("52", 32))
	rotated, err := getConfig()
	if err != nil {
		t.Fatal(err)
	}
	if rotated.portal.authenticated(req, time.Now()) {
		t.Fatal("rotated key accepted earlier login")
	}
}

func TestPortalLoginRateLimit(t *testing.T) {
	f := portalFixture(t)
	for i := 0; i < 8; i++ {
		if r := portalRequest(f, "POST", "/new_rc/login", "password=wrong", f.srv.URL); r.Code != 401 {
			t.Fatalf("incorrect response to failed sign in: %d", r.Code)
		}
	}
	r := portalRequest(f, "POST", "/new_rc/login", "password="+portalTestPassword, f.srv.URL)
	if r.Code != 429 || r.Header().Get("Retry-After") == "" || len(r.Result().Cookies()) != 0 {
		t.Fatal("over-limit login was not throttled")
	}
}

func TestPortalRequiresBothLoginAndDevicePairing(t *testing.T) {
	f := portalFixture(t)
	device, token, err := f.a.store.register("fixture device")
	if err != nil {
		t.Fatal(err)
	}
	code, _, err := f.a.store.pairing(device)
	if err != nil {
		t.Fatal(err)
	}
	pair := `{"code":"` + code + `"}`
	portal := validPortalLogin(t, f)
	if r := portalRequest(f, "GET", "/new_rc/api/devices", "", f.srv.URL, portal); r.Code != 401 {
		t.Fatal("portal login supplied device authorization")
	}
	if r := portalRequest(f, "POST", "/new_rc/api/pair", pair, f.srv.URL); r.Code != 401 {
		t.Fatal("pairing endpoint missing login requirement")
	}
	r := portalRequest(f, "POST", "/new_rc/api/pair", pair, f.srv.URL, portal)
	if r.Code != 200 || !strings.Contains(r.Body.String(), device) {
		t.Fatalf("authorized pairing failed: HTTP %d", r.Code)
	}
	var owner *http.Cookie
	for _, c := range r.Result().Cookies() {
		if c.Name == "rc_browser" {
			owner = c
		}
	}
	if owner == nil {
		t.Fatal("missing paired browser cookie")
	}
	if r := portalRequest(f, "GET", "/new_rc/api/devices", "", f.srv.URL, owner); r.Code != 401 {
		t.Fatal("device grant alone opened the controller")
	}
	if r := portalRequest(f, "GET", "/new_rc/api/devices", "", f.srv.URL, portal, owner); r.Code != 200 || !strings.Contains(r.Body.String(), device) {
		t.Fatal("paired device missing after login")
	}
	ws := websocket.Dialer{TLSClientConfig: f.srv.Client().Transport.(*http.Transport).TLSClientConfig}
	dial := func(path string, cookies []*http.Cookie, deviceToken string, accept bool) *websocket.Conn {
		t.Helper()
		h := http.Header{}
		if deviceToken != "" {
			h.Set("Authorization", "Bearer "+deviceToken)
		} else {
			h.Set("Origin", f.srv.URL)
		}
		req := &http.Request{Header: h}
		for _, c := range cookies {
			req.AddCookie(c)
		}
		conn, resp, err := ws.Dial("wss"+strings.TrimPrefix(f.srv.URL, "https")+path, h)
		if resp != nil && resp.Body != nil {
			defer resp.Body.Close()
		}
		if (err == nil) != accept {
			t.Fatalf("unexpected WebSocket access result: %s, want accepted=%t, error=%v", path, accept, err)
		}
		if conn != nil {
			t.Cleanup(func() { conn.Close() })
		}
		return conn
	}
	dial("/ws", []*http.Cookie{portal, owner}, "", false)
	dial("/new_rc/ws", []*http.Cookie{owner}, "", false)
	dial("/new_rc/ws", []*http.Cookie{portal}, "", false)
	dial("/new_rc/ws", []*http.Cookie{portal, owner}, token, false)
	phone := dial("/ws", nil, token, true)
	send(t, phone, message{"type": "ping"})
	recv(t, phone, "pong")
	web := dial("/new_rc/ws", []*http.Cookie{portal, owner}, "", true)
	send(t, web, message{"type": "connect", "deviceId": device})
	session := recv(t, web, "session")
	if got := recv(t, phone, "session"); got["sessionId"] != session["sessionId"] {
		t.Fatal("paired browser and phone received different sessions")
	}
}
