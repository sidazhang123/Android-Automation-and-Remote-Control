package main

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/gorilla/websocket"
)

func TestPortalOriginValidation(t *testing.T) {
	device, err := url.Parse("https://127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	c := config{host: device.Host, origin: device.String(), portal: &portalAuth{}, secure: true}
	for _, raw := range []string{"ftp://127.0.0.1:3389", "https://127.0.0.1:443", "https://127.0.0.1:3389/", "https://127.0.0.1:3389?q=1", "https://user@127.0.0.1:3389", "https://other.invalid:3389", "https://127.0.0.1:65536", "https://127.0.0.1:0"} {
		if c.configurePortalOrigin(raw, device) == nil {
			t.Fatalf("accepted %q", raw)
		}
	}
	if err := c.configurePortalOrigin("https://127.0.0.1:3389", device); err != nil {
		t.Fatal(err)
	}
	if !c.isPortalHost("127.0.0.1:3389") || c.isPortalHost("127.0.0.1") || !c.deviceHost("127.0.0.1:443") || c.deviceHost("127.0.0.1:3389") {
		t.Fatal("unexpected origin mapping")
	}
	c.portal = nil
	if c.configurePortalOrigin("https://127.0.0.1:3389", device) == nil {
		t.Fatal("accepted portal origin without portal authentication")
	}
}

func TestPairedPhoneAndControllerOnDistinctOrigins(t *testing.T) {
	const portalHost = "127.0.0.1:3389"
	const portalOrigin = "https://" + portalHost
	t.Setenv("RC_PORTAL_ORIGIN", portalOrigin)
	f := portalFixture(t)
	deviceHost := f.a.cfg.host
	deviceOrigin := f.srv.URL
	request := func(method, host, path, origin, body string, cookies ...*http.Cookie) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, "https://"+host+path, strings.NewReader(body))
		if origin != "" {
			req.Header.Set("Origin", origin)
		}
		if path == "/new_rc/login" {
			req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		} else {
			req.Header.Set("Content-Type", "application/json")
		}
		for _, c := range cookies {
			req.AddCookie(c)
		}
		w := httptest.NewRecorder()
		f.a.handler().ServeHTTP(w, req)
		return w
	}
	form := "password=" + portalTestPassword
	if got := request("POST", deviceHost, "/new_rc/login", portalOrigin, form); got.Code != 404 {
		t.Fatal("portal login available on device host")
	}
	if got := request("POST", portalHost, "/api/device/enroll", "", "{}"); got.Code != 404 {
		t.Fatal("device enrollment available on portal host")
	}
	if got := request("POST", portalHost, "/new_rc/login", deviceOrigin, form); got.Code != 403 {
		t.Fatal("foreign origin logged into portal")
	}
	login := request("POST", portalHost, "/new_rc/login", portalOrigin, form)
	if login.Code != 303 || len(login.Result().Cookies()) != 1 {
		t.Fatalf("portal login %d", login.Code)
	}
	portal := login.Result().Cookies()[0]
	page := request("GET", portalHost, "/new_rc/", "", "", portal)
	if page.Code != 200 || !strings.Contains(page.Header().Get("Content-Security-Policy"), "wss://"+portalHost+";") {
		t.Fatal("incorrect portal CSP or authentication")
	}

	id, token, err := f.a.store.register("split fixture phone")
	if err != nil {
		t.Fatal(err)
	}
	code, _, err := f.a.store.pairing(id)
	if err != nil {
		t.Fatal(err)
	}
	pair := `{"code":"` + code + `"}`
	if got := request("POST", portalHost, "/new_rc/api/pair", deviceOrigin, pair, portal); got.Code != 403 {
		t.Fatal("paired across origins")
	}
	p := request("POST", portalHost, "/new_rc/api/pair", portalOrigin, pair, portal)
	if p.Code != 200 || len(p.Result().Cookies()) != 1 {
		t.Fatalf("portal pairing %d", p.Code)
	}
	owner := p.Result().Cookies()[0]
	if owner.Path != "/new_rc/" || !owner.Secure {
		t.Fatal("incorrect grant cookie scope")
	}
	if got := request("GET", portalHost, "/new_rc/api/devices", portalOrigin, "", portal, owner); got.Code != 200 || !strings.Contains(got.Body.String(), id) {
		t.Fatal("paired device missing")
	}
	if got := request("GET", portalHost, "/new_rc/api/devices", deviceOrigin, "", portal, owner); got.Code != 403 {
		t.Fatal("legacy origin read portal devices")
	}
	wake := `{"deviceId":"` + id + `"}`
	if got := request("POST", portalHost, "/new_rc/api/wake", portalOrigin, wake, portal, owner); got.Code != 200 {
		t.Fatalf("wake registration not reachable through controller origin: %d", got.Code)
	}
	if got := request("POST", portalHost, "/new_rc/api/wake", portalOrigin, wake, owner); got.Code != 401 {
		t.Fatal("missing portal login accepted for wake")
	}
	if got := request("POST", portalHost, "/new_rc/api/wake", deviceOrigin, wake, portal, owner); got.Code != 403 {
		t.Fatal("different HTTPS origin registered pending wake")
	}
	if got := request("POST", deviceHost, "/api/device/wake-check", "", "{}"); got.Code != 401 {
		t.Fatalf("native check must reach device authentication: %d", got.Code)
	}
	if got := request("POST", portalHost, "/new_rc/api/device/wake-check", "", "{}", portal); got.Code != 404 {
		t.Fatal("native check exposed through controller namespace")
	}
	dial := func(host, path, origin, auth string, ok bool, cookies ...*http.Cookie) *websocket.Conn {
		h := http.Header{"Host": {host}}
		if origin != "" {
			h.Set("Origin", origin)
		}
		if auth != "" {
			h.Set("Authorization", "Bearer "+auth)
		}
		r := http.Request{Header: h}
		for _, c := range cookies {
			r.AddCookie(c)
		}
		d := websocket.Dialer{TLSClientConfig: f.srv.Client().Transport.(*http.Transport).TLSClientConfig}
		conn, resp, err := d.Dial("wss"+strings.TrimPrefix(f.srv.URL, "https")+path, h)
		if resp != nil && resp.Body != nil {
			resp.Body.Close()
		}
		if ok != (err == nil) {
			t.Fatalf("WebSocket %s %s accepted=%t: %v", host, path, ok, err)
		}
		if conn != nil {
			t.Cleanup(func() { conn.Close() })
		}
		return conn
	}
	dial(portalHost, "/new_rc/ws", deviceOrigin, "", false, portal, owner)
	dial(deviceHost, "/new_rc/ws", portalOrigin, "", false, portal, owner)
	dial(portalHost, "/ws", "", token, false)
	phone := dial(deviceHost, "/ws", "", token, true)
	web := dial(portalHost, "/new_rc/ws", portalOrigin, "", true, portal, owner)
	send(t, web, message{"type": "connect", "deviceId": id})
	accepted := recv(t, web, "session")
	if got := recv(t, phone, "session"); got["sessionId"] != accepted["sessionId"] {
		t.Fatal("separate origins did not share session")
	}
}
