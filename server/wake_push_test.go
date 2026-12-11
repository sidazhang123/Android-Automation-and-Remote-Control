// 验证浏览器订阅授权、VAPID 签名、退出订阅和推送服务清理；测试不访问外网。
package main

import (
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"io"
	"math/big"
	"net/http"
	"strings"
	"testing"
	"time"
)

type testPushTransport func(*http.Request) (*http.Response, error)

// 测试用 HTTP 传输，只将已构造的请求交给断言。
func (fn testPushTransport) RoundTrip(r *http.Request) (*http.Response, error) { return fn(r) }

// 验证授权注册、持久公钥、无负载签名请求、永久失效清理和撤销后的禁止投递。
func TestWakePushLifecycle(t *testing.T) {
	for _, endpoint := range []string{"https://fcm.googleapis.com/fcm/send/Chrome_example-1", "https://web.push.apple.com/Q_iPhone-example-1"} {
		t.Run(wakePushAudience(endpoint), func(t *testing.T) { checkWakePushLifecycle(t, endpoint) })
	}
}

// 对两类订阅使用同一组断言，核对各自的 audience、签名及清理过程。
func checkWakePushLifecycle(t *testing.T, endpoint string) {
	f := setup(t)
	id, _, browserToken := f.pair()
	owner := digest(browserToken)
	code, _, _ := f.request("/api/wake-push-key", "", "", nil)
	if code != 403 {
		t.Fatal(code)
	}
	code, keyReply, _ := f.request("/api/wake-push-key", "", browserToken, nil)
	if code != 200 {
		t.Fatal(code, keyReply)
	}
	key, err := f.a.store.wakeSigningKey()
	if err != nil {
		t.Fatal(err)
	}
	pub, err := key.PublicKey.ECDH()
	if err != nil || keyReply["publicKey"] != base64.RawURLEncoding.EncodeToString(pub.Bytes()) {
		t.Fatal("public key mismatch")
	}
	record := message{"subscription": message{"endpoint": endpoint, "expirationTime": nil, "keys": message{"auth": "not-retained"}}}
	subscribe := func() {
		t.Helper()
		code, _, _ := f.request("/api/wake-push", "", browserToken, record)
		if code != 200 {
			t.Fatal(code)
		}
	}
	subscribe()
	now := time.Now()
	calls := 0
	status := 201
	client := &http.Client{Transport: testPushTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.String() != endpoint || r.Method != http.MethodPost || r.ContentLength != 0 || r.Header.Get("TTL") != "120" {
			t.Fatal("invalid push envelope")
		}
		auth := r.Header.Get("Authorization")
		parts := strings.Split(strings.TrimPrefix(auth, "vapid t="), ", k=")
		if len(parts) != 2 || parts[1] != keyReply["publicKey"] {
			t.Fatal("invalid VAPID public key")
		}
		token := strings.Split(parts[0], ".")
		if len(token) != 3 {
			t.Fatal("invalid token")
		}
		claims, err := base64.RawURLEncoding.DecodeString(token[1])
		var c struct {
			Aud, Sub string
			Exp      int64
		}
		if err != nil || json.Unmarshal(claims, &c) != nil || c.Aud != wakePushAudience(endpoint) || c.Sub == "" || c.Exp != now.Add(12*time.Hour).Unix() {
			t.Fatal("invalid claims")
		}
		sig, err := base64.RawURLEncoding.DecodeString(token[2])
		h := sha256.Sum256([]byte(token[0] + "." + token[1]))
		if err != nil || len(sig) != 64 || !ecdsa.Verify(&key.PublicKey, h[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
			t.Fatal("invalid signature")
		}
		return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(""))}, nil
	})}
	if f.a.deliverWakeNotice(id, owner, client, now) || calls != 1 {
		t.Fatal("initial delivery")
	}
	first, _ := f.a.pushAuthorization(wakePushAudience(endpoint), now)
	second, err := f.a.pushAuthorization(wakePushAudience(endpoint), now.Add(time.Hour))
	if err != nil || first != second {
		t.Fatal("short-interval VAPID rotation")
	}
	status = 410
	f.a.deliverWakeNotice(id, owner, client, now)
	f.a.deliverWakeNotice(id, owner, client, now)
	if calls != 2 {
		t.Fatal("expired endpoint received another request")
	}
	subscribe()
	code, _, _ = f.request("/api/wake-push", "", browserToken, message{"remove": true, "endpoint": endpoint})
	if code != 200 {
		t.Fatal(code)
	}
	f.a.deliverWakeNotice(id, owner, client, now)
	subscribe()
	if err := f.a.store.revoke(id); err != nil {
		t.Fatal(err)
	}
	f.a.deliverWakeNotice(id, owner, client, now)
	if calls != 2 {
		t.Fatal("removed subscription or revoked grant received a push")
	}
}

// 仅已知的浏览器推送服务可接收无载荷通知。
func TestWakePushEndpointRestrictions(t *testing.T) {
	for _, bad := range []string{"https://127.0.0.1/wp/test-token", "https://fcm.googleapis.com:443/wp/test-token", "https://fcm.googleapis.com/wp/test-token?to=else", "https://fcm.googleapis.com/admin/test-token", "https://user@fcm.googleapis.com/wp/test-token"} {
		if wakePushAudience(bad) != "" {
			t.Fatal(bad)
		}
	}
}
