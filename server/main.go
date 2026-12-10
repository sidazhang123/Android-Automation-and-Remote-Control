package main

import (
	"crypto/hmac"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

type config struct {
	origin, host, listen, dbPath, web, enrollment, turnSecret string
	secure                                                    bool
	cert, key                                                 string
	stun, turn                                                []string
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}
func iceURLs(raw string, turn bool) ([]string, error) {
	var out []string
	for _, base := range strings.Split(raw, ",") {
		rawURL := strings.TrimSpace(base)
		if rawURL == "" {
			continue
		}
		u, err := url.Parse(rawURL)
		if err != nil || u.Opaque == "" || strings.ContainsAny(u.Opaque, "/@# \t\r\n") || u.Fragment != "" {
			return nil, errors.New("invalid ICE URL")
		}
		if turn {
			if u.Scheme != "turn" && u.Scheme != "turns" {
				return nil, errors.New("invalid TURN URL")
			}
		} else if u.Scheme != "stun" {
			return nil, errors.New("invalid STUN URL")
		}
		if u.RawQuery != "" && u.RawQuery != "transport=tcp" && u.RawQuery != "transport=udp" {
			return nil, errors.New("invalid ICE transport")
		}
		out = append(out, rawURL)
	}
	return out, nil
}
func getConfig() (config, error) {
	c := config{origin: strings.TrimRight(env("RC_ORIGIN", "http://127.0.0.1:8787"), "/"), listen: env("RC_LISTEN", "127.0.0.1:8787"), dbPath: env("RC_DATABASE", "state/remote.sqlite"), web: env("RC_WEB", "../web"), enrollment: os.Getenv("RC_ENROLLMENT_TOKEN"), turnSecret: os.Getenv("RC_TURN_SECRET")}
	u, err := url.Parse(c.origin)
	if err != nil || u.User != nil || u.Host == "" || u.Path != "" || u.Fragment != "" || u.RawQuery != "" {
		return c, errors.New("invalid RC_ORIGIN")
	}
	c.host = u.Host
	c.secure = u.Scheme == "https"
	if !c.secure && (u.Scheme != "http" || (u.Hostname() != "localhost" && !net.ParseIP(u.Hostname()).IsLoopback())) {
		return c, errors.New("HTTPS origin required outside localhost")
	}
	addr, _, err := net.SplitHostPort(c.listen)
	c.cert, c.key = os.Getenv("RC_TLS_CERT"), os.Getenv("RC_TLS_KEY")
	if (c.cert == "") != (c.key == "") {
		return c, errors.New("set both TLS certificate and key")
	}
	if err != nil || net.ParseIP(addr) == nil || (!net.ParseIP(addr).IsLoopback() && !(c.secure && c.cert != "") && os.Getenv("RC_LOOPBACK_PUBLISHED_CONTAINER") != "1") {
		return c, errors.New("public listeners require TLS; default listener is loopback")
	}
	if c.enrollment != "" && len(c.enrollment) < 32 {
		return c, errors.New("RC_ENROLLMENT_TOKEN must contain at least 32 bytes")
	}
	if c.stun, err = iceURLs(os.Getenv("RC_STUN_URLS"), false); err != nil {
		return c, err
	}
	if c.turn, err = iceURLs(os.Getenv("RC_TURN_URLS"), true); err != nil {
		return c, err
	}
	if len(c.turn) > 0 && (len(c.turnSecret) < 32 || c.turnSecret == c.enrollment) {
		return c, errors.New("TURN requires a separate secret of at least 32 bytes")
	}
	return c, nil
}

type rateWindow struct {
	count int
	until time.Time
}
type app struct {
	cfg     config
	store   *store
	hub     *hub
	ratesMu sync.Mutex
	rates   map[string]rateWindow
}

func (a *app) limited(key string, max int) bool {
	a.ratesMu.Lock()
	defer a.ratesMu.Unlock()
	now := time.Now()
	if len(a.rates) > 2048 {
		for k, v := range a.rates {
			if !v.until.After(now) {
				delete(a.rates, k)
			}
		}
	}
	w, ok := a.rates[key]
	if !ok && len(a.rates) > 4096 {
		return true
	}
	if !w.until.After(now) {
		w = rateWindow{until: now.Add(time.Minute)}
	}
	w.count++
	a.rates[key] = w
	return w.count > max
}

type message map[string]any

func respond(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
func fault(w http.ResponseWriter, status int, code string) {
	respond(w, status, message{"error": code})
}
func body(r *http.Request, w http.ResponseWriter, v any) bool {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
	d.DisallowUnknownFields()
	if d.Decode(v) != nil || d.Decode(&struct{}{}) != io.EOF {
		fault(w, 400, "invalid_request")
		return false
	}
	return true
}
func bearer(r *http.Request) string {
	v := r.Header.Get("Authorization")
	if !strings.HasPrefix(v, "Bearer ") {
		return ""
	}
	return strings.TrimPrefix(v, "Bearer ")
}
func browser(r *http.Request) string {
	c, e := r.Cookie("rc_browser")
	if e != nil {
		return ""
	}
	return c.Value
}
func (a *app) register(w http.ResponseWriter, r *http.Request) {
	var b struct{ EnrollmentToken, Name string }
	if !body(r, w, &b) {
		return
	}
	if a.cfg.enrollment == "" || !hmac.Equal(digest(b.EnrollmentToken), digest(a.cfg.enrollment)) {
		fault(w, 403, "denied")
		return
	}
	name := strings.TrimSpace(b.Name)
	if name == "" || len(name) > 160 {
		fault(w, 400, "invalid_name")
		return
	}
	id, token, err := a.store.register(name)
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	log.Print("event=device_registered device=", id)
	respond(w, 200, message{"deviceId": id, "deviceToken": token})
}
func (a *app) enroll(w http.ResponseWriter, r *http.Request) {
	var b struct{ Name, InstallationKey string }
	if !body(r, w, &b) {
		return
	}
	name := strings.TrimSpace(b.Name)
	if name == "" || len(name) > 160 {
		fault(w, 400, "invalid_name")
		return
	}
	key, err := base64.RawURLEncoding.Strict().DecodeString(b.InstallationKey)
	if err != nil || len(key) != 32 || base64.RawURLEncoding.EncodeToString(key) != b.InstallationKey {
		fault(w, 400, "invalid_installation_key")
		return
	}
	id, token, err := a.store.enroll(name, key)
	if errors.Is(err, errCapacity) {
		fault(w, 429, "registration_capacity")
		return
	}
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	respond(w, 200, message{"deviceId": id, "deviceToken": token})
}
func (a *app) deviceAction(w http.ResponseWriter, r *http.Request) {
	id, err := a.store.device(bearer(r))
	if err != nil {
		fault(w, 401, "unauthorized")
		return
	}
	if r.URL.Path == "/api/device/pairing" {
		code, exp, e := a.store.pairing(id)
		if errors.Is(e, errCapacity) {
			fault(w, 429, "pairing_capacity")
			return
		}
		if e != nil {
			fault(w, 500, "storage_error")
			return
		}
		respond(w, 200, message{"code": code, "expiresAt": time.Unix(exp, 0).UTC().Format(time.RFC3339)})
		return
	}
	a.hub.mu.Lock()
	err = a.store.revoke(id)
	if err == nil {
		if s := a.hub.active[id]; s != nil {
			a.hub.end(s, "revoked")
		}
	}
	a.hub.mu.Unlock()
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	log.Print("event=grants_revoked device=", id)
	respond(w, 200, message{"ok": true})
}
func (a *app) pair(w http.ResponseWriter, r *http.Request) {
	var b struct{ Code string }
	if !body(r, w, &b) {
		return
	}
	token, id, e := a.store.pair(b.Code, browser(r))
	if errors.Is(e, errCapacity) {
		fault(w, 429, "pairing_capacity")
		return
	}
	if e != nil {
		fault(w, 403, "invalid_or_expired_code")
		return
	}
	http.SetCookie(w, &http.Cookie{Name: "rc_browser", Value: token, Path: "/", MaxAge: 30 * 24 * 3600, HttpOnly: true, Secure: a.cfg.secure, SameSite: http.SameSiteStrictMode})
	respond(w, 200, message{"ok": true, "deviceId": id})
}
func (a *app) devices(w http.ResponseWriter, r *http.Request) {
	token := browser(r)
	if token == "" {
		fault(w, 401, "unpaired")
		return
	}
	out, err := a.store.list(digest(token))
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	a.hub.mu.Lock()
	for i := range out {
		out[i].Online = a.hub.devices[out[i].ID] != nil
	}
	a.hub.mu.Unlock()
	respond(w, 200, message{"devices": out})
}
func (a *app) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/device/enroll", a.enroll)
	mux.HandleFunc("POST /api/device/register", a.register)
	mux.HandleFunc("POST /api/device/pairing", a.deviceAction)
	mux.HandleFunc("POST /api/device/revoke", a.deviceAction)
	mux.HandleFunc("POST /api/pair", a.pair)
	mux.HandleFunc("GET /api/devices", a.devices)
	mux.HandleFunc("GET /ws", a.socket)
	files := http.FileServer(http.Dir(a.cfg.web))
	mux.HandleFunc("GET /", func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.URL.Path, "/.") || strings.HasPrefix(r.URL.Path, "/api/") || (strings.HasSuffix(r.URL.Path, "/") && r.URL.Path != "/") {
			http.NotFound(w, r)
			return
		}
		files.ServeHTTP(w, r)
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.EqualFold(r.Host, a.cfg.host) {
			fault(w, 403, "invalid_host")
			return
		}
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self' "+strings.Replace(a.cfg.origin, "http", "ws", 1)+"; img-src 'self' data:; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; object-src 'none'")
		if strings.HasPrefix(r.URL.Path, "/api/") || r.URL.Path == "/ws" {
			w.Header().Set("Cache-Control", "no-store")
			if origin := r.Header.Get("Origin"); origin != "" && origin != a.cfg.origin {
				fault(w, 403, "invalid_origin")
				return
			}
			if site := r.Header.Get("Sec-Fetch-Site"); site == "cross-site" {
				fault(w, 403, "invalid_origin")
				return
			}
			if r.Method == "POST" && r.URL.Path == "/api/pair" && r.Header.Get("Origin") != a.cfg.origin {
				fault(w, 403, "invalid_origin")
				return
			}
			if r.Method == "POST" {
				host, _, _ := net.SplitHostPort(r.RemoteAddr)
				limit := 30
				sensitive := r.URL.Path == "/api/device/enroll" || r.URL.Path == "/api/pair"
				if sensitive {
					limit = 8
				}
				if a.limited(host+r.URL.Path, limit) || (sensitive && a.limited("global"+r.URL.Path, 40)) {
					w.Header().Set("Retry-After", "60")
					fault(w, 429, "rate_limit")
					return
				}
			}
		}
		mux.ServeHTTP(w, r)
	})
}
func main() {
	c, err := getConfig()
	if err != nil {
		log.Fatal(err)
	}
	s, err := openStore(c.dbPath)
	if err != nil {
		log.Fatal("cannot initialize database")
	}
	defer s.db.Close()
	a := &app{cfg: c, store: s, rates: map[string]rateWindow{}}
	a.hub = newHub(s, c)
	go func() {
		for range time.Tick(time.Hour) {
			if e := s.prune(time.Now()); e != nil {
				log.Print("event=prune_failed")
			}
		}
	}()
	srv := &http.Server{Addr: c.listen, Handler: a.handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 75 * time.Second, MaxHeaderBytes: 8192}
	log.Print("event=listening address=", c.listen)
	if c.cert != "" {
		log.Fatal(srv.ListenAndServeTLS(c.cert, c.key))
	}
	log.Fatal(srv.ListenAndServe())
}
