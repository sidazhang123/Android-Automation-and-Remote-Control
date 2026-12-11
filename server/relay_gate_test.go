// 经真实 WebSocket 覆盖中继预协商、候选的媒体段/凭据匹配、首因记录及清理。
package main

import (
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const gateCandidate = "candidate:1 1 udp 100 192.0.2.22 53123 typ relay"
const gateLayout = "v=0\r\na=group:BUNDLE v d\r\na=ice-ufrag:xyz\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:v\r\na=sendonly\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=mid:d\r\n"

// gateConnections 只在浏览器握手声明新能力，设备仍通过原来的 ready 路径接入。
func gateConnections(t *testing.T, f *fixture) (*websocket.Conn, *websocket.Conn, *session) {
	t.Helper()
	id, token, owner := f.pair()
	phone := f.ws(token, "")
	h := http.Header{"Origin": {f.srv.URL}, "Cookie": {"rc_browser=" + owner}}
	web, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(f.srv.URL, "http")+"/ws?relayGate=1", h)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { web.Close() })
	send(t, web, message{"type": "connect", "deviceId": id, "relayOnly": true})
	if recv(t, web, "session")["relayGate"] != true || recv(t, phone, "session")["relayGate"] != true {
		t.Fatal("gate not negotiated")
	}
	f.a.hub.mu.Lock()
	s := f.a.hub.active[id]
	f.a.hub.mu.Unlock()
	return web, phone, s
}

// gateBarrier 等待之前同一端点的消息完成处理，不需要为测试假设跨连接的到达顺序。
func gateBarrier(t *testing.T, c *websocket.Conn) {
	t.Helper()
	send(t, c, message{"type": "ping"})
	recv(t, c, "pong")
}

// TestGateFirstAnswerHasCompatibleRelay 检查早到 offer/晚到候选，且初始放行后的 restart 仍透明。
func TestGateFirstAnswerHasCompatibleRelay(t *testing.T) {
	f := setup(t)
	web, phone, s := gateConnections(t, f)
	offer := gateLayout + "a=" + gateCandidate + " ufrag xyz\r\na=end-of-candidates\r\n"
	send(t, web, message{"type": "offer", "sessionId": s.id, "sdp": offer})
	gateBarrier(t, web)
	gateBarrier(t, phone)
	send(t, phone, message{"type": "ready", "sessionId": s.id})
	recv(t, web, "ready")
	recv(t, phone, "relay")
	if got := recv(t, phone, "offer")["sdp"]; got != gateLayout {
		t.Fatal("initial offer altered non-candidate attributes or leaked a candidate")
	}
	answer := strings.ReplaceAll(gateLayout, "xyz", "abcd")
	send(t, phone, message{"type": "answer", "sessionId": s.id, "sdp": answer})
	send(t, phone, message{"type": "candidate", "sessionId": s.id, "candidate": message{"candidate": gateCandidate + " ufrag old", "sdpMid": "v", "sdpMLineIndex": 0}})
	send(t, phone, message{"type": "candidate", "sessionId": s.id, "candidate": message{"candidate": gateCandidate, "sdpMid": "v", "sdpMLineIndex": 1}})
	gateBarrier(t, phone)
	gateBarrier(t, web)
	send(t, phone, message{"type": "candidate", "sessionId": s.id, "candidate": message{"candidate": gateCandidate + " ufrag abcd", "sdpMid": "v", "sdpMLineIndex": 0}})
	got := recv(t, web, "answer")["sdp"].(string)
	expected := strings.Replace(answer, "m=application", "a="+gateCandidate+" ufrag abcd\r\nm=application", 1)
	if got != expected {
		t.Fatal("relay belongs in accepted answer video m-line")
	}
	for _, want := range []string{gateCandidate + " ufrag xyz", ""} {
		c := recv(t, phone, "candidate")["candidate"].(map[string]any)
		if c["candidate"] != want || c["sdpMid"] != "d" || c["sdpMLineIndex"] != 1.0 {
			t.Fatal("original offer candidates were lost or misrouted", c)
		}
	}
	gateBarrier(t, web)
	gateBarrier(t, phone)
	again := strings.ReplaceAll(offer, "xyz", "restarted")
	send(t, web, message{"type": "offer", "sessionId": s.id, "sdp": again})
	if recv(t, phone, "offer")["sdp"] != again {
		t.Fatal("subsequent restart passed through the initial gate")
	}
}

// TestGateNonbundleAndLimit 防止在独立 transport 上误放行，保持候选缓存和首轮时限有界。
func TestGateNonbundleAndLimit(t *testing.T) {
	raw := strings.Replace(gateLayout, "a=group:BUNDLE v d\r\n", "", 1)
	desc, _, ok := splitGateSDP(raw)
	if !ok {
		t.Fatal("unbundled layout")
	}
	a, b := uint16(0), uint16(1)
	g := relayGate{web: gatePeer{desc: desc, candidates: []iceCandidate{{Index: &a, Candidate: gateCandidate}}}, phone: gatePeer{desc: desc, candidates: []iceCandidate{{Index: &b, Candidate: gateCandidate}}}}
	if i, _ := g.relayPair(); i >= 0 {
		t.Fatal("candidate pair crossed unbundled transports")
	}
	f := setup(t)
	web, phone, s := gateConnections(t, f)
	f.a.hub.mu.Lock()
	s.gate.timer.Reset(20 * time.Millisecond)
	f.a.hub.mu.Unlock()
	if m := recv(t, web, "end"); m["reason"] != "relay_gate_timeout" {
		t.Fatal(m)
	}
	recv(t, phone, "end")
	f.a.hub.mu.Lock()
	defer f.a.hub.mu.Unlock()
	if f.a.hub.slot != nil || s.gate != nil || s.firstEnd.actor != "server" {
		t.Fatal("gate resources retained")
	}
}

// TestFirstDisconnectActor 验证控制通道/画面就绪后，web/phone 各自的应用结束、显式关闭及 EOF。
func TestFirstDisconnectActor(t *testing.T) {
	for _, tc := range []struct {
		role, kind, expected string
		code                 int
	}{
		{"web", "end", "web_user_disconnect", 0}, {"phone", "end", "control_closed", 0},
		{"web", "close", "ws_close", 1000}, {"phone", "close", "ws_close", 1000},
		{"web", "eof", "ws_eof", 1006}, {"phone", "eof", "ws_eof", 1006},
	} {
		t.Run(tc.role+"_"+tc.kind, func(t *testing.T) {
			f := setup(t)
			web, phone, s := gateConnections(t, f)
			send(t, phone, message{"type": "ready", "sessionId": s.id})
			recv(t, web, "ready")
			recv(t, phone, "relay")
			for _, pair := range []struct {
				c    *websocket.Conn
				kind string
			}{{web, "offer"}, {phone, "answer"}} {
				send(t, pair.c, message{"type": pair.kind, "sessionId": s.id, "sdp": gateLayout + "a=" + gateCandidate + "\r\n"})
				if pair.kind == "offer" {
					recv(t, phone, "offer")
				}
			}
			recv(t, web, "answer")
			recv(t, phone, "candidate")
			for _, stage := range []string{"first-frame", "control-open"} {
				send(t, web, message{"type": "relay-diag", "sessionId": s.id, "stage": stage, "value": 1})
			}
			gateBarrier(t, web)
			p, other := web, phone
			if tc.role == "phone" {
				p, other = phone, web
			}
			switch tc.kind {
			case "end":
				send(t, p, message{"type": "end", "sessionId": s.id, "reason": tc.expected})
			case "close":
				if err := p.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(tc.code, "private text"), time.Now().Add(time.Second)); err != nil {
					t.Fatal(err)
				}
			case "eof":
				p.Close()
			}
			recv(t, other, "end")
			f.a.hub.mu.Lock()
			defer f.a.hub.mu.Unlock()
			e := s.firstEnd
			if e.actor != tc.role || e.leg != tc.role || e.cause != tc.expected || e.code != tc.code || s.relayOutcome() != "browser_presented_frame_and_control" {
				t.Fatalf("%+v", e)
			}
			if strings.Contains(s.relaySummary("peer_ended"), "private text") {
				t.Fatal("free text leaked")
			}
		})
	}
}
