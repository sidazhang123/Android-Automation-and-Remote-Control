// 浏览器明确订阅后，使用 Web Push 通知移动 Chrome 手机已上线。推送不携带远控数据。
package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"sync"
	"time"
)

// 仅接受控制端浏览器生成的 Web Push 订阅地址。
var chromePushPath = regexp.MustCompile(`^/(fcm/send|wp)/[A-Za-z0-9_:.=-]{8,}$`)
var applePushPath = regexp.MustCompile(`^/[A-Za-z0-9_-][A-Za-z0-9_=-]{7,}$`)
var wakePushClient = &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
	return http.ErrUseLastResponse
}}

// 创建订阅表；VAPID 密钥在首次请求订阅时生成，随服务数据库一起迁移。
func (s *store) initWakePush() error {
	_, err := s.db.Exec(`CREATE TABLE IF NOT EXISTS wake_push_subscriptions (
		browser BLOB PRIMARY KEY, endpoint TEXT NOT NULL UNIQUE)`)
	return err
}

// 读取本部署的签名密钥。并发首次订阅通过 SQLite 唯一约束选定同一把密钥。
func (s *store) wakeSigningKey() (*ecdsa.PrivateKey, error) {
	const query = "SELECT value FROM server_meta WHERE key='wake_vapid'"
	var der []byte
	err := s.db.QueryRow(query).Scan(&der)
	if errors.Is(err, sql.ErrNoRows) {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, err
		}
		der, err = x509.MarshalECPrivateKey(key)
		if err != nil {
			return nil, err
		}
		if _, err = s.db.Exec("INSERT OR IGNORE INTO server_meta(key,value) VALUES('wake_vapid',?)", der); err != nil {
			return nil, err
		}
		if err = s.db.QueryRow(query).Scan(&der); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	key, err := x509.ParseECPrivateKey(der)
	if err != nil {
		return nil, err
	}
	if key.Curve != elliptic.P256() {
		return nil, errors.New("invalid VAPID curve")
	}
	return key, nil
}

// 订阅、公钥和取消操作均要求浏览器至少拥有一项有效设备授权。
func (a *app) pushOwner(w http.ResponseWriter, r *http.Request) []byte {
	token := browser(r)
	owner := digest(token)
	var allowed bool
	if err := a.store.db.QueryRow("SELECT EXISTS(SELECT 1 FROM grants WHERE browser=? AND exp>?)", owner, time.Now().Unix()).Scan(&allowed); err != nil {
		fault(w, 500, "storage_error")
		return nil
	}
	if token == "" || !allowed {
		fault(w, 403, "unpaired")
		return nil
	}
	return owner
}

// 提供 PushManager.subscribe 所需的 P-256 非压缩公钥。
func (a *app) wakePushKey(w http.ResponseWriter, r *http.Request) {
	if a.pushOwner(w, r) == nil {
		return
	}
	key, err := a.store.wakeSigningKey()
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	pub, err := key.PublicKey.ECDH()
	if err != nil {
		fault(w, 500, "storage_error")
		return
	}
	respond(w, 200, message{"publicKey": base64.RawURLEncoding.EncodeToString(pub.Bytes())})
}

// 校验端点并返回对应的 VAPID audience。iOS 主屏幕网页与 Android Chrome 使用不同推送服务。
func wakePushAudience(endpoint string) string {
	u, err := url.Parse(endpoint)
	if err != nil || len(endpoint) > 4096 || u.Scheme != "https" || u.User != nil ||
		u.RawPath != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" {
		return ""
	}
	switch u.Host {
	case "fcm.googleapis.com":
		if chromePushPath.MatchString(u.Path) {
			return "https://" + u.Host
		}
	case "web.push.apple.com":
		if applePushPath.MatchString(u.Path) {
			return "https://" + u.Host
		}
	}
	return ""
}

// 一个配对浏览器保存一个订阅，取消操作也只影响当前浏览器关联的端点。
func (a *app) wakePushSubscription(w http.ResponseWriter, r *http.Request) {
	owner := a.pushOwner(w, r)
	if owner == nil {
		return
	}
	var data struct {
		Remove       bool
		Endpoint     string
		Subscription *struct {
			Endpoint       string
			ExpirationTime *float64
			Keys           map[string]string
		}
	}
	if !body(r, w, &data) {
		return
	}
	var err error
	if data.Remove && data.Subscription == nil && wakePushAudience(data.Endpoint) != "" {
		_, err = a.store.db.Exec("DELETE FROM wake_push_subscriptions WHERE browser=? AND endpoint=?", owner, data.Endpoint)
	} else if !data.Remove && data.Endpoint == "" && data.Subscription != nil && wakePushAudience(data.Subscription.Endpoint) != "" {
		_, err = a.store.db.Exec(`INSERT INTO wake_push_subscriptions(browser,endpoint) VALUES(?,?)
			ON CONFLICT(browser) DO UPDATE SET endpoint=excluded.endpoint`, owner, data.Subscription.Endpoint)
	} else {
		fault(w, 400, "unsupported_push_subscription")
		return
	}
	if err != nil {
		fault(w, 409, "push_subscription_unavailable")
		return
	}
	respond(w, 200, message{"ok": true})
}

// 为指定推送服务签发短期 RFC 8292 VAPID 授权，签名编码为 JOSE 的定长 R、S。
func wakeAuthorization(key *ecdsa.PrivateKey, audience, contact string, now time.Time) (string, error) {
	enc := base64.RawURLEncoding
	header := enc.EncodeToString([]byte(`{"typ":"JWT","alg":"ES256"}`))
	claims, err := json.Marshal(map[string]any{"aud": audience, "sub": contact, "exp": now.Add(12 * time.Hour).Unix()})
	if err != nil {
		return "", err
	}
	payload := header + "." + enc.EncodeToString(claims)
	hash := sha256.Sum256([]byte(payload))
	r, s, err := ecdsa.Sign(rand.Reader, key, hash[:])
	if err != nil {
		return "", err
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	pub, err := key.PublicKey.ECDH()
	if err != nil {
		return "", err
	}
	return "vapid t=" + payload + "." + enc.EncodeToString(sig) + ", k=" + enc.EncodeToString(pub.Bytes()), nil
}

// APNs 要求复用签名令牌。缓存最多包括两个已允许的源，各自独立刷新。
type wakeAuthorizationCache struct {
	sync.Mutex
	entries map[string]wakeAuthorizationEntry
}
type wakeAuthorizationEntry struct {
	value string
	renew time.Time
}

// 同一服务实例复用有效令牌，提前一小时轮换，应用服务器私钥由持久存储提供。
func (a *app) pushAuthorization(audience string, now time.Time) (string, error) {
	a.wakeAuth.Lock()
	defer a.wakeAuth.Unlock()
	if entry := a.wakeAuth.entries[audience]; now.Before(entry.renew) {
		return entry.value, nil
	}
	key, err := a.store.wakeSigningKey()
	if err != nil {
		return "", err
	}
	contact := a.cfg.origin
	if a.cfg.portalHost != "" {
		contact = "https://" + a.cfg.portalHost
	}
	auth, err := wakeAuthorization(key, audience, contact, now)
	if err == nil {
		if a.wakeAuth.entries == nil {
			a.wakeAuth.entries = make(map[string]wakeAuthorizationEntry, 2)
		}
		a.wakeAuth.entries[audience] = wakeAuthorizationEntry{auth, now.Add(11 * time.Hour)}
	}
	return auth, err
}

// 针对每个仍有授权的请求者发送无负载就绪提示。接收端被系统暂缓时仅在短期内保留。
func (a *app) deliverWakeNotice(device string, owner []byte, client *http.Client, now time.Time) (retry bool) {
	var endpoint string
	err := a.store.db.QueryRow(`SELECT p.endpoint FROM wake_push_subscriptions p JOIN grants g
		ON p.browser=g.browser WHERE g.device=? AND p.browser=? AND g.exp>?`, device, owner, now.Unix()).Scan(&endpoint)
	if errors.Is(err, sql.ErrNoRows) {
		return false
	}
	if err != nil {
		return true
	}
	audience := wakePushAudience(endpoint)
	if audience == "" {
		return false
	}
	auth, err := a.pushAuthorization(audience, now)
	if err != nil {
		return true
	}
	req, err := http.NewRequest(http.MethodPost, endpoint, nil)
	if err != nil {
		return false
	}
	req.Header.Set("Authorization", auth)
	req.Header.Set("TTL", "120")
	req.Header.Set("Urgency", "high")
	req.Header.Set("Topic", "rc-ready")
	res, err := client.Do(req)
	if err != nil {
		log.Print("event=wake_push_transport_unavailable")
		return true
	}
	defer res.Body.Close()
	if res.StatusCode/100 == 2 {
		log.Printf("event=wake_push_accepted service=%s status=%d", audience, res.StatusCode)
		return false
	}
	if res.StatusCode == 404 || res.StatusCode == 410 {
		_, _ = a.store.db.Exec("DELETE FROM wake_push_subscriptions WHERE browser=? AND endpoint=?", owner, endpoint)
		return false
	}
	log.Printf("event=wake_push_failed status=%d", res.StatusCode)
	return res.StatusCode >= 500
}

// 手机上线后才排队投递。网络访问从协调锁外执行，瞬断重试时重新核验配对和订阅。
func (a *app) notifyWakeReady(device string, owners [][]byte) {
	for _, owner := range owners {
		go func(owner []byte) {
			if a.deliverWakeNotice(device, owner, wakePushClient, time.Now()) {
				time.Sleep(5 * time.Second)
				a.deliverWakeNotice(device, owner, wakePushClient, time.Now())
			}
		}(owner)
	}
}
