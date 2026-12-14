// 浏览器入口登录和路由隔离。原生设备路径仅允许显式列出的设备请求。
package main

import (
	"crypto/hmac"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"html/template"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"strconv"
	"strings"
	"time"
)

const portalPath = "/new_rc"
const portalLifetime = 365 * 24 * time.Hour
const portalCookieName = "rc_portal"
const portalRounds = 600000

type portalAuth struct {
	salt, passwordHash, signingKey []byte
}

func (c *config) configurePortalOrigin(raw string, device *url.URL) error {
	if raw == "" {
		return nil
	}
	u, err := url.Parse(raw)
	if err != nil || c.portal == nil || !c.secure || u.Scheme != "https" || u.User != nil ||
		!strings.EqualFold(device.Hostname(), u.Hostname()) || u.Path != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" {
		return errors.New("RC_PORTAL_ORIGIN must be an HTTPS origin on the device service hostname")
	}
	port, err := strconv.Atoi(u.Port())
	if err != nil || port < 1 || port > 65535 || strconv.Itoa(port) != u.Port() ||
		port == 443 || u.Port() == device.Port() {
		return errors.New("RC_PORTAL_ORIGIN must specify a distinct, non-default HTTPS port")
	}
	c.portalOrigin, c.portalHost = u.String(), u.Host
	return nil
}

func (c config) deviceHost(host string) bool {
	if strings.EqualFold(host, c.host) {
		return true
	}
	if !c.secure {
		return false
	}
	if strings.HasSuffix(c.host, ":443") {
		return strings.EqualFold(host, strings.TrimSuffix(c.host, ":443"))
	}
	_, _, err := net.SplitHostPort(c.host)
	return err != nil && strings.EqualFold(host, c.host+":443")
}

// Device and controller requests share the hub and database, not their browser origin.
func (c config) isPortalHost(host string) bool {
	return c.portalHost != "" && strings.EqualFold(host, c.portalHost)
}

func (c config) requestOrigin(r *http.Request) string {
	if c.isPortalHost(r.Host) {
		return c.portalOrigin
	}
	return c.origin
}

func loadPortal(secure bool) (*portalAuth, error) {
	prefix := os.Getenv("RC_PORTAL_PATH")
	hash := os.Getenv("RC_PORTAL_PASSWORD_HASH")
	key := os.Getenv("RC_PORTAL_COOKIE_KEY")
	if prefix == "" && hash == "" && key == "" {
		return nil, nil
	}
	if prefix != portalPath || !secure {
		return nil, errors.New("controller portal requires HTTPS and RC_PORTAL_PATH=/new_rc")
	}
	saltHex, digestHex, ok := strings.Cut(hash, ":")
	salt, saltErr := hex.DecodeString(saltHex)
	passwordHash, hashErr := hex.DecodeString(digestHex)
	signingKey, keyErr := hex.DecodeString(key)
	if !ok || saltErr != nil || len(salt) != 16 || hashErr != nil || len(passwordHash) != 32 ||
		keyErr != nil || len(signingKey) != 32 || hmac.Equal(passwordHash, signingKey) {
		return nil, errors.New("invalid controller password verifier or cookie signing key")
	}
	return &portalAuth{salt: salt, passwordHash: passwordHash, signingKey: signingKey}, nil
}

func (p *portalAuth) signature(payload []byte) []byte {
	mac := hmac.New(sha256.New, p.signingKey)
	// Changing either the password verifier or the signing key invalidates earlier logins.
	mac.Write(p.passwordHash)
	mac.Write(payload)
	return mac.Sum(nil)
}

func (p *portalAuth) cookie(expires time.Time) *http.Cookie {
	payload := make([]byte, 8+16)
	binary.BigEndian.PutUint64(payload, uint64(expires.Unix()))
	rand.Read(payload[8:])
	value := base64.RawURLEncoding.EncodeToString(append(payload, p.signature(payload)...))
	return &http.Cookie{Name: portalCookieName, Value: value, Path: portalPath + "/",
		Expires: expires, MaxAge: int(portalLifetime.Seconds()), HttpOnly: true, Secure: true, SameSite: http.SameSiteLaxMode}
}

func (p *portalAuth) authenticated(r *http.Request, now time.Time) bool {
	c, err := r.Cookie(portalCookieName)
	if err != nil {
		return false
	}
	const payloadSize = 8 + 16
	token, err := base64.RawURLEncoding.Strict().DecodeString(c.Value)
	if err != nil || len(token) != payloadSize+sha256.Size || !hmac.Equal(token[payloadSize:], p.signature(token[:payloadSize])) {
		return false
	}
	end := int64(binary.BigEndian.Uint64(token))
	return end > now.Unix() && end <= now.Add(portalLifetime).Unix()
}

var loginPage = template.Must(template.New("login").Parse(`<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="theme-color" content="#104b49"><title>登录 · 设备远控台</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#f4f7f5;color:#182f2d;font:1rem/1.5 system-ui,sans-serif}
main{width:min(100% - 2rem,25rem);margin:clamp(3rem,12vh,8rem) auto;padding:1.75rem;background:white;border:1px solid #c9d7d0;border-radius:.75rem}
h1{margin:0 0 1.5rem;font-size:1.5rem}label,button{font-weight:600}input,button{width:100%;min-height:3rem;border-radius:.4rem;font:inherit}
input{margin:.4rem 0 1rem;padding:.55rem .7rem;border:1px solid #72877c}button{background:#155c52;color:white;border:0;cursor:pointer}
:focus-visible{outline:3px solid #38847a;outline-offset:2px}p{color:#52675f;font-size:.875rem;margin:1rem 0 0}[role=alert]{color:#a03222;margin:0 0 .9rem}
</style></head><body><main><h1>登录设备远控台</h1><form action="./login" method="post">
<label for="password">登录密码</label><input id="password" name="password" type="password" required autocomplete="current-password">
{{if .}}<p role="alert">{{.}}</p>{{end}}<button type="submit">登录</button></form>
<p>此浏览器的登录有效期为 365 天。</p></main></body></html>`))

func showLogin(w http.ResponseWriter, code int, notice string) {
	// Preserve Origin on the browser's same-origin form POST, including password retries.
	w.Header().Set("Referrer-Policy", "same-origin")
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.WriteHeader(code)
	_ = loginPage.Execute(w, notice)
}

func (a *app) portalLogin(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Origin") != a.cfg.requestOrigin(r) || r.Header.Get("Sec-Fetch-Site") == "cross-site" {
		fault(w, http.StatusForbidden, "invalid_origin")
		return
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if a.limited("portal-login/"+host, 8) || a.limited("portal-login-global", 40) {
		w.Header().Set("Retry-After", "60")
		showLogin(w, http.StatusTooManyRequests, "尝试次数过多，请在一分钟后重试。")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 4096)
	if err := r.ParseForm(); err != nil || len(r.PostForm["password"]) != 1 || r.PostForm.Get("password") == "" {
		showLogin(w, http.StatusBadRequest, "请输入登录密码。")
		return
	}
	p := a.cfg.portal
	check, err := pbkdf2.Key(sha256.New, r.PostForm.Get("password"), p.salt, portalRounds, sha256.Size)
	if err != nil || !hmac.Equal(check, p.passwordHash) {
		showLogin(w, http.StatusUnauthorized, "密码错误，请重试。")
		return
	}
	http.SetCookie(w, p.cookie(time.Now().Add(portalLifetime)))
	http.Redirect(w, r, portalPath+"/", http.StatusSeeOther)
}

func (a *app) portalRoutes(core http.Handler) http.Handler {
	browserRoutes := http.StripPrefix(portalPath, core)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		p := r.URL.Path
		if r.URL.RawPath != "" || (p != path.Clean(p) && p != path.Clean(p)+"/") {
			http.NotFound(w, r)
			return
		}
		if a.cfg.portalHost != "" {
			portalRequest := p == portalPath || strings.HasPrefix(p, portalPath+"/")
			if portalRequest != a.cfg.isPortalHost(r.Host) {
				http.NotFound(w, r)
				return
			}
		}
		switch p {
		case "/api/device/enroll", "/api/device/register", "/api/device/pairing", "/api/device/revoke", "/api/device/wake-check", "/api/device/automation/sync":
			core.ServeHTTP(w, r)
			return
		case "/ws":
			if bearer(r) == "" {
				http.NotFound(w, r)
				return
			}
			core.ServeHTTP(w, r)
			return
		case portalPath:
			target := portalPath + "/"
			if r.URL.RawQuery != "" {
				target += "?" + r.URL.RawQuery
			}
			http.Redirect(w, r, target, http.StatusPermanentRedirect)
			return
		case portalPath + "/login":
			if r.Method == http.MethodPost {
				a.portalLogin(w, r)
			} else if r.Method == http.MethodGet {
				http.Redirect(w, r, portalPath+"/", http.StatusSeeOther)
			} else {
				w.Header().Set("Allow", "GET, POST")
				w.WriteHeader(http.StatusMethodNotAllowed)
			}
			return
		}
		if !strings.HasPrefix(p, portalPath+"/") || strings.HasPrefix(p, portalPath+"/api/device/") ||
			(p == portalPath+"/ws" && bearer(r) != "") {
			http.NotFound(w, r)
			return
		}
		if !a.cfg.portal.authenticated(r, time.Now()) {
			if p == portalPath+"/" && (r.Method == http.MethodGet || r.Method == http.MethodHead) {
				showLogin(w, http.StatusOK, "")
			} else {
				fault(w, http.StatusUnauthorized, "login_required")
			}
			return
		}
		browserRoutes.ServeHTTP(w, r)
	})
}
