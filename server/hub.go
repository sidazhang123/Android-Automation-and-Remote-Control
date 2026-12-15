package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"maps"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

type peer struct {
	conn            *websocket.Conn
	out             chan any
	done            chan struct{}
	once            sync.Once
	device          string
	standbyRevision int64
	owner           []byte
	session         *session
	nextTouch       time.Time
	gateCap         bool
	terminal        atomic.Pointer[endObservation]
}

func (p *peer) close() {
	p.once.Do(func() {
		close(p.done)
		if p.conn != nil {
			p.conn.Close()
		}
	})
}
func (p *peer) send(v any) bool {
	select {
	case <-p.done:
		return false
	case p.out <- v:
		return true
	default:
		p.stop(p.observed("server", "send_queue_full", 0))
		return false
	}
}
func (p *peer) fail(code string) { p.send(message{"type": "error", "code": code, "message": code}) }

type session struct {
	id                    string
	phone, web            *peer
	directOnly, relayOnly bool
	ready, offered, relay bool
	startupRelay          []message
	started               time.Time
	diag                  relayDiagnostics
	gate                  *relayGate
	firstEnd              endObservation
}
type hub struct {
	mu        sync.Mutex
	store     *store
	cfg       config
	devices   map[string]*peer
	active    map[string]*session
	slot      *session
	peers     int
	wakeReady func(string, [][]byte)
}

func newHub(s *store, c config) *hub {
	return &hub{store: s, cfg: c, devices: map[string]*peer{}, active: map[string]*session{}}
}
func (s *session) send(m message) { s.web.send(m); s.phone.send(m) }
func (h *hub) end(s *session, reason string) {
	h.endAt(s, reason, endObservation{actor: "server", leg: "none", cause: reason, at: time.Now()})
}

// endAt 在分发清理消息前冻结最先观察到的结束事件；仍发送原协议对应的结束原因。
func (h *hub) endAt(s *session, reason string, observed endObservation) {
	if s.web.session != s || s.phone.session != s {
		return
	}
	s.firstEnd = observed
	for _, p := range []*peer{s.web, s.phone} {
		if e := p.terminal.Load(); e != nil && !e.at.Before(s.started) && e.at.Before(s.firstEnd.at) {
			s.firstEnd = *e
		}
	}
	if s.gate != nil {
		s.gate.timer.Stop()
		s.gate = nil
	}
	delete(h.active, s.phone.device)
	s.web.session = nil
	s.phone.session = nil
	if h.slot == s {
		h.slot = nil
	}
	s.send(message{"type": "end", "sessionId": s.id, "reason": reason})
	if s.relay {
		log.Print(s.relaySummary(reason))
	}
	log.Print("event=session_ended diag=", relayDiagID(s.id), " reason=", reason, s.firstEnd.suffix())
}
func (h *hub) attach(p *peer) bool {
	h.mu.Lock()
	var owners [][]byte
	if p.device != "" {
		connected := standbyEvent{Standby: "connected", Revision: p.standbyRevision}
		if current, err := h.store.standbyEvent(p.device, connected, time.Now()); err != nil || !current {
			h.mu.Unlock()
			return false
		}
		_ = h.store.touch(p.device)
		p.nextTouch = time.Now().Add(6 * time.Hour)
		if old := h.devices[p.device]; old != nil {
			if old.session != nil {
				h.endAt(old.session, "device_reconnected", p.observed("phone", "device_reconnected", 0))
			}
			old.close()
		}
		h.devices[p.device] = p
		// 手机已鉴权上线，一次上线可满足多名浏览器的待唤醒请求。
		var err error
		if owners, err = h.store.completeWake(p.device, time.Now()); err != nil {
			log.Print("event=wake_ack_failed")
		}
	}
	h.mu.Unlock()
	if len(owners) != 0 && h.wakeReady != nil {
		h.wakeReady(p.device, owners)
	}
	return true
}
func (h *hub) detach(p *peer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if p.session != nil {
		observed := p.observed(p.role(), "transport_ended", 0)
		if e := p.terminal.Load(); e != nil {
			observed = *e
		}
		h.endAt(p.session, "peer_disconnected", observed)
	}
	if h.devices[p.device] == p {
		delete(h.devices, p.device)
	}
	h.peers--
	p.close()
}
func (h *hub) open(p *peer, id string, directOnly, relayOnly bool) {
	if p.device != "" || !h.store.grant(p.owner, id) {
		p.fail("forbidden")
		return
	}
	phone := h.devices[id]
	if phone == nil {
		p.fail("device_offline")
		return
	}
	if p.session != nil || phone.session != nil {
		p.fail("device_busy")
		return
	}
	if directOnly && relayOnly {
		p.fail("invalid_message")
		return
	}
	s := &session{id: secret(18), phone: phone, web: p, directOnly: directOnly, relayOnly: relayOnly, started: time.Now()}
	servers := peerICEServers{web: []message{}, phone: []message{}}
	if relayOnly {
		var code string
		servers, code = h.reserveRelay(s)
		if code != "" {
			p.fail(code)
			return
		}
		s.startupRelay = servers.phone
	} else if len(h.cfg.stun) > 0 {
		servers.web = []message{{"urls": h.cfg.stun}}
		servers.phone = servers.web
	}
	p.session = s
	phone.session = s
	h.active[id] = s
	m := message{"type": "session", "sessionId": s.id, "deviceId": id, "iceServers": servers.web, "directOnly": directOnly, "relayDiagnostics": true}
	if relayOnly {
		m["relayOnly"] = true
		if p.gateCap {
			m["relayGate"] = true
			s.gate = &relayGate{}
			gate := s.gate
			gate.timer = time.AfterFunc(time.Until(s.started.Add(15*time.Second)), func() {
				h.mu.Lock()
				defer h.mu.Unlock()
				if h.active[id] == s && s.gate == gate {
					h.end(s, "relay_gate_timeout")
				}
			})
		}
	}
	phoneMessage := maps.Clone(m)
	phoneMessage["iceServers"] = servers.phone
	s.web.send(m)
	s.phone.send(phoneMessage)
	log.Print("event=session_started diag=", relayDiagID(s.id))
}

// The caller holds h.mu across reservation and session setup, including on the first offer.
type peerICEServers struct{ web, phone []message }

func (h *hub) reserveRelay(s *session) (peerICEServers, string) {
	if len(h.cfg.turn) == 0 {
		return peerICEServers{}, "relay_unavailable"
	}
	if h.slot != nil && h.slot != s {
		return peerICEServers{}, "relay_busy"
	}
	h.slot = s
	s.relay = true
	exp := time.Now().Add(time.Hour).Unix()
	log.Print("event=relay_issued diag=", relayDiagID(s.id))
	return peerICEServers{h.relayServers(s, exp, "web"), h.relayServers(s, exp, "phone")}, ""
}

// relayServers 为已取得中继席位的单一端点签发带角色的凭据，服务端日志仅关联匿名会话。
func (h *hub) relayServers(s *session, exp int64, role string) []message {
	username := fmt.Sprintf("%d:%s:%s", exp, s.id, role)
	mac := hmac.New(sha1.New, []byte(h.cfg.turnSecret))
	mac.Write([]byte(username))
	credentials := message{"urls": h.cfg.turn, "username": username, "credential": base64.StdEncoding.EncodeToString(mac.Sum(nil))}
	servers := []message{credentials}
	if !s.relayOnly && len(h.cfg.stun) > 0 {
		servers = append(servers, message{"urls": h.cfg.stun})
	}
	return servers
}
func (h *hub) relay(s *session, p *peer) {
	if p != s.web || s.directOnly || !s.ready || !s.offered {
		p.fail("relay_denied")
		return
	}
	servers, code := h.reserveRelay(s)
	if code != "" {
		p.fail(code)
		return
	}
	s.web.send(message{"type": "relay", "sessionId": s.id, "iceServers": servers.web})
	s.phone.send(message{"type": "relay", "sessionId": s.id, "iceServers": servers.phone})
}

type in struct {
	Type       string        `json:"type"`
	Session    string        `json:"sessionId"`
	Device     string        `json:"deviceId"`
	DirectOnly bool          `json:"directOnly"`
	RelayOnly  bool          `json:"relayOnly"`
	SDP        string        `json:"sdp"`
	Candidate  *iceCandidate `json:"candidate"`
	Reason     string        `json:"reason"`
	Stage      string        `json:"stage"`
	Value      *int          `json:"value"`
}

func strict(raw []byte, m *in) bool {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	return dec.Decode(m) == nil && dec.Decode(&struct{}{}) == io.EOF
}
func (h *hub) handle(p *peer, raw []byte) {
	received := time.Now()
	var m in
	if !strict(raw, &m) {
		p.fail("invalid_message")
		return
	}
	if m.Type == "ping" {
		p.send(message{"type": "pong"})
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if m.Type == "connect" {
		h.open(p, m.Device, m.DirectOnly, m.RelayOnly)
		return
	}
	s := p.session
	if m.Type == "relay-diag" {
		// 迟到或超过额度的诊断只丢弃，避免破坏下一次会话或引发重新协商。
		if s != nil && s.id == m.Session && s.relay && m.Value != nil && len(raw) <= 256 && (m.Stage != "web-start-issue" || p == s.web) {
			s.diag.endpoint(p == s.phone).report(m.Stage, *m.Value)
		}
		return
	}
	if s == nil || s.id != m.Session {
		p.fail("invalid_session")
		return
	}
	if !h.store.grant(s.web.owner, s.phone.device) {
		h.end(s, "authorization_expired")
		return
	}
	to := s.phone
	if p == s.phone {
		to = s.web
	}
	fwd := message{"type": m.Type, "sessionId": s.id}
	switch m.Type {
	case "ready":
		if p != s.phone || s.ready {
			p.fail("unexpected_ready")
			return
		}
		s.ready = true
		if s.startupRelay != nil {
			// Existing Android agents enable TURN and its bitrate cap on a relay message.
			// Queue it to the phone before the browser can send its first offer.
			p.send(message{"type": "relay", "sessionId": s.id, "iceServers": s.startupRelay})
			s.startupRelay = nil
		}
	case "offer", "answer":
		if (!s.relay || s.directOnly) && strings.Contains(strings.ToLower(m.SDP), " typ relay") {
			p.fail("relay_denied")
			return
		}
		if (!s.ready && !(s.gate != nil && m.Type == "offer")) || (m.Type == "offer" && p != s.web) || (m.Type == "answer" && (p != s.phone || !s.offered)) || len(m.SDP) > 96*1024 || !strings.HasPrefix(m.SDP, "v=0") {
			p.fail("invalid_sdp")
			return
		}
		if m.Type == "offer" {
			s.offered = true
		}
		fwd["sdp"] = m.SDP
	case "candidate":
		c := m.Candidate
		if c == nil || len(c.Candidate) > 4096 || strings.ContainsAny(c.Candidate, "\r\n\x00") || (c.Candidate != "" && !strings.HasPrefix(c.Candidate, "candidate:")) || (c.Mid != nil && len(*c.Mid) > 64) || (c.Ufrag != nil && len(*c.Ufrag) > 256) {
			p.fail("invalid_candidate")
			return
		}
		if s.directOnly || !s.relay {
			if strings.Contains(" "+strings.ToLower(c.Candidate)+" ", " typ relay ") {
				p.fail("relay_denied")
				return
			}
		}
		fwd["candidate"] = c
	case "relay":
		h.relay(s, p)
		return
	case "end":
		reason := "peer_ended"
		if p == s.phone {
			switch m.Reason {
			case "wake_failed", "local_unlock_required", "wake_timeout", "capture_permission", "capture_bind", "capture_mirror":
				reason = m.Reason
			case "设备端会话失败：需要本机 Root 采集授权或系统录屏许可", "设备端会话失败：未取得 Root shell 授权":
				reason = "capture_permission"
			case "设备端会话失败：Root 采集助手未能建立 Binder 连接":
				reason = "capture_bind"
			case "设备端会话失败：Root 助手已连接，但系统未能建立屏幕镜像":
				reason = "capture_mirror"
			}
		}
		h.endAt(s, reason, endObservation{actor: p.role(), leg: p.role(), cause: p.endCause(m.Reason), at: received})
		return
	default:
		p.fail("unsupported_message")
		return
	}
	if s.gate != nil && (m.Type == "offer" || m.Type == "answer" || m.Type == "candidate" || m.Type == "ready") {
		if cause := s.gate.accept(s, p, m); cause != "" {
			h.end(s, cause)
		}
		return
	}
	s.forward(to, p, fwd, m)
}

// forward 仅在真实入队时记录协商证据，使用和发往对端完全一致的 SDP 或候选。
func (s *session) forward(to, p *peer, fwd message, m in) {
	if to.send(fwd) && s.relay {
		d := s.diag.endpoint(p == s.phone)
		switch m.Type {
		case "candidate":
			if !d.Trickle && relayCandidate(m.Candidate.Candidate) {
				d.Trickle = true
			}
		case "offer", "answer":
			d.SDP = true
			if !d.Embedded {
				d.Embedded = sdpRelayCandidate(m.SDP)
			}
		}
	}
}
func (h *hub) check(p *peer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if p.device != "" && time.Now().After(p.nextTouch) {
		if h.store.touch(p.device) == nil {
			p.nextTouch = time.Now().Add(6 * time.Hour)
		}
	}
	s := p.session
	if s == nil {
		return
	}
	if !h.store.grant(s.web.owner, s.phone.device) {
		h.end(s, "authorization_expired")
		return
	}
	if !s.ready && time.Since(s.started) > 60*time.Second {
		h.end(s, "device_not_ready")
	}
}
func (a *app) socket(w http.ResponseWriter, r *http.Request) {
	p := &peer{out: make(chan any, 80), done: make(chan struct{}), gateCap: r.URL.Query().Get("relayGate") == "1"}
	if token := bearer(r); token != "" {
		id, e := a.store.device(token)
		if e != nil {
			fault(w, 401, "unauthorized")
			return
		}
		p.device = id
		if q := r.URL.Query(); q.Has("standbyRevision") {
			n, err := strconv.ParseInt(q.Get("standbyRevision"), 10, 64)
			if err != nil || n <= 0 || len(q["standbyRevision"]) != 1 {
				fault(w, 400, "invalid_request")
				return
			}
			p.standbyRevision = n
		}
	} else {
		token := browser(r)
		if token == "" || r.Header.Get("Origin") != a.cfg.requestOrigin(r) {
			fault(w, 401, "unpaired")
			return
		}
		p.owner = digest(token)
		out, e := a.store.list(p.owner)
		if e != nil || len(out) == 0 {
			fault(w, 401, "unpaired")
			return
		}
	}
	h := a.hub
	h.mu.Lock()
	if h.peers >= 64 {
		h.mu.Unlock()
		fault(w, 429, "connection_limit")
		return
	}
	h.peers++
	h.mu.Unlock()
	up := websocket.Upgrader{HandshakeTimeout: 5 * time.Second, CheckOrigin: func(r *http.Request) bool { o := r.Header.Get("Origin"); return o == "" || o == a.cfg.requestOrigin(r) }}
	conn, e := up.Upgrade(w, r, nil)
	if e != nil {
		h.mu.Lock()
		h.peers--
		h.mu.Unlock()
		return
	}
	p.conn = conn
	defer h.detach(p)
	if !h.attach(p) {
		return
	}
	defaultClose := conn.CloseHandler()
	conn.SetCloseHandler(func(code int, reason string) error {
		cause := p.endCause(reason)
		if cause == "app_end_unclassified" {
			cause = "ws_close"
		}
		p.note(p.observed(p.role(), cause, code))
		return defaultClose(code, reason)
	})
	conn.SetReadLimit(100 * 1024)
	renew := func() { conn.SetReadDeadline(time.Now().Add(85 * time.Second)) }
	renew()
	conn.SetPongHandler(func(string) error { renew(); return nil })
	go func() {
		t := time.NewTicker(30 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-p.done:
				return
			case v := <-p.out:
				conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
				if err := conn.WriteJSON(v); err != nil {
					p.stop(p.observed("server", transportCause(err, true), 0))
					return
				}
			case <-t.C:
				h.check(p)
				if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)); err != nil {
					p.stop(p.observed("server", transportCause(err, true), 0))
					return
				}
			}
		}
	}()
	start := time.Now()
	count := 0
	for {
		kind, raw, e := conn.ReadMessage()
		if e != nil {
			p.note(p.readFailure(e))
			return
		}
		renew()
		if time.Since(start) > time.Minute {
			start = time.Now()
			count = 0
		}
		count++
		if kind != websocket.TextMessage || count > 720 {
			cause := "unexpected_ws_opcode"
			if count > 720 {
				cause = "message_rate_limit"
			}
			p.note(p.observed("server", cause, 0))
			return
		}
		h.handle(p, raw)
	}
}
