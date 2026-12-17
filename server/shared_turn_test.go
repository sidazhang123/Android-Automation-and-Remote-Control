// 共享端口的连接生命周期、TLS 分流与 TURN 互通测试，仅使用本机网络。
package main

import (
	"bytes"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/pion/turn/v4"
)

// sharedConnProbe 记录底层写入与关闭次数，用关闭错误模拟已断开的连接。
type sharedConnProbe struct {
	net.Conn
	writes, closes int
}

// Write 接收整段数据，避免用计时断言判断是否分段。
func (p *sharedConnProbe) Write(b []byte) (int, error) {
	p.writes++
	return len(b), nil
}

// Close 模拟关闭时底层连接已经断开。
func (p *sharedConnProbe) Close() error {
	p.closes++
	return net.ErrClosed
}

// 大块写入应原样转交，重复关闭或底层报错均不能占用其他连接的槽位。
func TestSharedSlotWriteAndClose(t *testing.T) {
	slots := make(chan struct{}, 2)
	slots <- struct{}{}
	slots <- struct{}{}
	raw := &sharedConnProbe{}
	c := &slotConn{Conn: raw, slots: slots}
	payload := make([]byte, 64<<10)
	if n, err := c.Write(payload); err != nil || n != len(payload) || raw.writes != 1 {
		t.Fatalf("write: n=%d err=%v calls=%d", n, err, raw.writes)
	}
	for range 2 {
		if err := c.Close(); err != net.ErrClosed || raw.closes != 1 || len(slots) != 1 {
			t.Fatalf("close: err=%v calls=%d slots=%d", err, raw.closes, len(slots))
		}
	}
}

// 对端在握手前断开，TLS 关闭仍应释放底层连接的槽位。
func TestSharedSlotEarlyDisconnect(t *testing.T) {
	raw, peer := net.Pipe()
	slots := make(chan struct{}, 1)
	slots <- struct{}{}
	secure := tls.Server(&slotConn{Conn: raw, slots: slots}, &tls.Config{MinVersion: tls.VersionTLS12})
	peer.Close()
	if err := secure.Handshake(); err == nil {
		t.Fatal("unexpected successful handshake")
	}
	secure.Close()
	if len(slots) != 0 {
		t.Fatal("slot not released after handshake failure")
	}
}

func TestEmbeddedRelayUsesControllerPort(t *testing.T) {
	t.Setenv("RC_ORIGIN", "https://relay.example")
	t.Setenv("RC_TLS_CERT", "test.crt")
	t.Setenv("RC_TLS_KEY", "test.key")
	t.Setenv("RC_SHARED_TURN_IP", "192.0.2.2")
	t.Setenv("RC_TURN_SECRET", strings.Repeat("r", 32))
	t.Setenv("RC_PORTAL_PATH", "/new_rc")
	t.Setenv("RC_PORTAL_PASSWORD_HASH", strings.Repeat("00", 16)+":"+strings.Repeat("33", 32))
	t.Setenv("RC_PORTAL_COOKIE_KEY", strings.Repeat("55", 32))
	for _, entry := range []struct{ origin, portal, want string }{
		{"https://relay.example", "", "443"},
		{"https://relay.example:8443", "", "8443"},
		{"https://relay.example", "https://relay.example:3389", "3389"},
	} {
		t.Setenv("RC_ORIGIN", entry.origin)
		t.Setenv("RC_PORTAL_ORIGIN", entry.portal)
		cfg, err := getConfig()
		if err != nil || len(cfg.turn) != 1 || cfg.turn[0] != "turns:relay.example:"+entry.want+"?transport=tcp" || cfg.origin != entry.origin {
			t.Fatalf("unexpected advertised relay for %s and %s: %v %v", entry.origin, entry.portal, cfg.turn, err)
		}
	}
}

func TestSharedPortServesHTTPSAndAuthenticatedRelay(t *testing.T) {
	// 用真实 TLS TURN 分配与双向探测核对服务端证据，不使用外部网络。
	trace, err := os.CreateTemp(t.TempDir(), "turn-path-")
	if err != nil {
		t.Fatal(err)
	}
	prior := log.Writer()
	log.SetOutput(trace)
	defer func() { log.SetOutput(prior); trace.Close() }()
	template := httptest.NewTLSServer(nil)
	defer template.Close()
	roots := x509.NewCertPool()
	roots.AddCert(template.Certificate())
	security := &tls.Config{RootCAs: roots, ServerName: "127.0.0.1", MinVersion: tls.VersionTLS12}
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := l.Addr().String()
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) })}
	cfg := config{host: "localhost", sharedRelayIP: net.IPv4(192, 0, 2, 22), turnSecret: rand.Text()}
	done := make(chan error, 1)
	go func() { done <- serveSharedListener(server, cfg, template.TLS.Certificates[0], l) }()
	defer func() {
		server.Close()
		l.Close()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Error("shared listener did not stop")
		}
	}()
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: security}, Timeout: 5 * time.Second}
	defer client.CloseIdleConnections()
	resp, err := client.Get("https://" + address + "/")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 204 {
		t.Fatal(resp.StatusCode)
	}
	sid := "local-test-session"
	roles := []string{"web", "phone"}
	var endpoints [2]net.PacketConn
	var peers [2]*turn.Client
	for i := range peers {
		username, password, err := turn.GenerateLongTermTURNRESTCredentials(cfg.turnSecret, sid+":"+roles[i], time.Minute)
		if err != nil {
			t.Fatal(err)
		}
		conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, "tcp", address, security)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		peer, err := turn.NewClient(&turn.ClientConfig{Conn: turn.NewSTUNConn(conn), TURNServerAddr: address, Username: username, Password: password})
		if err != nil {
			t.Fatal(err)
		}
		defer peer.Close()
		if err = peer.Listen(); err != nil {
			t.Fatal(err)
		}
		endpoints[i], err = peer.Allocate()
		if err != nil {
			t.Fatal(err)
		}
		defer endpoints[i].Close()
		peers[i] = peer
	}
	for i, peer := range peers {
		if err = peer.CreatePermission(endpoints[1-i].LocalAddr()); err != nil {
			t.Fatal(err)
		}
	}
	for i, from := range endpoints {
		to := endpoints[1-i]
		sent := append([]byte("shared-port-check"), byte(i))
		if _, err = from.WriteTo(sent, to.LocalAddr()); err != nil {
			t.Fatal(err)
		}
		to.SetReadDeadline(time.Now().Add(3 * time.Second))
		var data [64]byte
		n, _, err := to.ReadFrom(data[:])
		if err != nil || !bytes.Equal(sent, data[:n]) {
			t.Fatalf("relay packet %d: %v, %v", i, data[:n], err)
		}
		// 请求由网页发起，成功响应由手机返回。同一探测再发一次验证去重。
		packet := []byte{byte(i), 1, 0, 0, 0x21, 0x12, 0xa4, 0x42, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
		for range 2 {
			if _, err = from.WriteTo(packet, to.LocalAddr()); err != nil {
				t.Fatal(err)
			}
			n, _, err = to.ReadFrom(data[:])
			if err != nil || !bytes.Equal(packet, data[:n]) {
				t.Fatalf("binding packet %d failed: %v", i, err)
			}
		}
	}
	record, err := os.ReadFile(trace.Name())
	if err != nil {
		t.Fatal(err)
	}
	lines := string(record)
	for _, key := range []string{"web stage=allocated", "phone stage=allocated", "web stage=request-from-client", "phone stage=request-at-peer-relay", "phone stage=response-from-client", "web stage=response-at-peer-relay"} {
		if strings.Count(lines, "diag="+relayDiagID(sid)+" side="+key) != 1 {
			t.Fatalf("missing or repeated TURN stage %s", key)
		}
	}
	if strings.Contains(lines, sid) || strings.Contains(lines, cfg.sharedRelayIP.String()) || strings.Contains(lines, address) {
		t.Fatal("TURN diagnostics exposed session or endpoint")
	}
}
