package main

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestDeviceSocketRoutesAndClientAddress(t *testing.T) {
	t.Setenv("RC_PORTAL_ORIGIN", "https://127.0.0.1:3389")
	t.Setenv("RC_DEVICE_SOCKET", filepath.Join(t.TempDir(), "device.sock"))
	f := portalFixture(t)
	private, public := f.a.transportHandler(true), f.a.handler()
	req := func(h http.Handler, host, method, path string, ips ...string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, "https://"+host+path, strings.NewReader("{}"))
		r.Header.Set("Origin", f.a.cfg.requestOrigin(r))
		r.Header["X-Real-Ip"] = ips
		r.Header.Set("X-Forwarded-For", "192.0.2.200")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}
	device, portal := f.a.cfg.host, f.a.cfg.portalHost
	for _, p := range []string{"/new_rc/login", "/new_rc/", "/new_rc/api/devices", "/new_rc/ws", "/api/pair", "/ws", "/health"} {
		for _, host := range []string{device, portal} {
			if w := req(private, host, "GET", p, "192.0.2.1"); w.Code != 404 {
				t.Fatalf("private %s %s returned %d", host, p, w.Code)
			}
		}
	}
	if w := req(public, device, "POST", "/api/device/enroll", "192.0.2.1"); w.Code != 404 {
		t.Fatalf("device path exposed on public TCP: %d", w.Code)
	}
	for _, ips := range [][]string{nil, {""}, {"192.0.2.1", "192.0.2.2"}, {"192.0.2.1, 192.0.2.2"}, {"fe80::1%lo"}, {"host.example"}} {
		if w := req(private, device, "POST", "/api/device/enroll", ips...); w.Code != 400 || !strings.Contains(w.Body.String(), "invalid_proxy_address") {
			t.Fatalf("invalid proxy IP %v accepted: %d", ips, w.Code)
		}
	}
	for _, ip := range []string{"192.0.2.1", "::ffff:192.0.2.1", "2001:db8::1"} {
		req(private, device, "POST", "/api/device/enroll", ip)
	}
	if f.a.rates["192.0.2.1/api/device/enroll"].count != 2 || f.a.rates["2001:db8::1/api/device/enroll"].count != 1 {
		t.Fatal("device requests were not counted against trusted client IP")
	}
	for _, ip := range []string{"192.0.2.1", "2001:db8::1"} {
		req(public, portal, "POST", "/new_rc/login", ip)
	}
	if f.a.rates["portal-login/192.0.2.1"].count != 2 {
		// httptest.NewRequest uses 192.0.2.1:1234 for the transport peer.
		t.Fatal("public TCP used a forwarded header for login rate limiting")
	}
}
