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
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

type peer struct {
	conn      *websocket.Conn
	out       chan any
	done      chan struct{}
	once      sync.Once
	device    string
	owner     []byte
	session   *session
	nextTouch time.Time
}

func (p *peer) close() {
	p.once.Do(func() {
		close(p.done)
		if p.conn != nil {
			p.conn.Close()
		}
	})
}
func (p *peer) send(v any) {
	select {
	case <-p.done:
	case p.out <- v:
	default:
		p.close()
	}
}
func (p *peer) fail(code string) { p.send(message{"type": "error", "code": code, "message": code}) }

type session struct {
	id                                string
	phone, web                        *peer
	directOnly, ready, offered, relay bool
	started                           time.Time
}
type hub struct {
	mu      sync.Mutex
	store   *store
	cfg     config
	devices map[string]*peer
	active  map[string]*session
	slot    *session
	peers   int
}

func newHub(s *store, c config) *hub {
	return &hub{store: s, cfg: c, devices: map[string]*peer{}, active: map[string]*session{}}
}
func (s *session) send(m message) { s.web.send(m); s.phone.send(m) }
func (h *hub) end(s *session, reason string) {
	delete(h.active, s.phone.device)
	s.web.session = nil
	s.phone.session = nil
	if h.slot == s {
		h.slot = nil
	}
	s.send(message{"type": "end", "sessionId": s.id, "reason": reason})
	log.Print("event=session_ended device=", s.phone.device, " reason=", reason)
}
func (h *hub) attach(p *peer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if p.device != "" {
		_ = h.store.touch(p.device)
		p.nextTouch = time.Now().Add(6 * time.Hour)
		if old := h.devices[p.device]; old != nil {
			if old.session != nil {
				h.end(old.session, "device_reconnected")
			}
			old.close()
		}
		h.devices[p.device] = p
	}
}
func (h *hub) detach(p *peer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if p.session != nil {
		h.end(p.session, "peer_disconnected")
	}
	if h.devices[p.device] == p {
		delete(h.devices, p.device)
	}
	h.peers--
	p.close()
}
func (h *hub) open(p *peer, id string, only bool) {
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
	s := &session{id: secret(18), phone: phone, web: p, directOnly: only, started: time.Now()}
	p.session = s
	phone.session = s
	h.active[id] = s
	servers := []message{}
	if len(h.cfg.stun) > 0 {
		servers = append(servers, message{"urls": h.cfg.stun})
	}
	s.send(message{"type": "session", "sessionId": s.id, "deviceId": id, "iceServers": servers, "directOnly": only})
	log.Print("event=session_started device=", id)
}
func (h *hub) relay(s *session, p *peer) {
	if p != s.web || s.directOnly || !s.ready || !s.offered {
		p.fail("relay_denied")
		return
	}
	if len(h.cfg.turn) == 0 {
		p.fail("relay_unavailable")
		return
	}
	if h.slot != nil && h.slot != s {
		p.fail("relay_busy")
		return
	}
	h.slot = s
	s.relay = true
	username := fmt.Sprintf("%d:%s", time.Now().Add(1*time.Hour).Unix(), s.id)
	mac := hmac.New(sha1.New, []byte(h.cfg.turnSecret))
	mac.Write([]byte(username))
	credentials := message{"urls": h.cfg.turn, "username": username, "credential": base64.StdEncoding.EncodeToString(mac.Sum(nil))}
	servers := []message{credentials}
	if len(h.cfg.stun) > 0 {
		servers = append(servers, message{"urls": h.cfg.stun})
	}
	s.send(message{"type": "relay", "sessionId": s.id, "iceServers": servers})
	log.Print("event=relay_issued device=", s.phone.device)
}

type in struct {
	Type       string `json:"type"`
	Session    string `json:"sessionId"`
	Device     string `json:"deviceId"`
	DirectOnly bool   `json:"directOnly"`
	SDP        string `json:"sdp"`
	Candidate  *struct {
		Candidate string  `json:"candidate"`
		Mid       *string `json:"sdpMid"`
		Index     *uint16 `json:"sdpMLineIndex"`
	} `json:"candidate"`
	Reason string `json:"reason"`
}

func strict(raw []byte, m *in) bool {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	return dec.Decode(m) == nil && dec.Decode(&struct{}{}) == io.EOF
}
func (h *hub) handle(p *peer, raw []byte) {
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
		h.open(p, m.Device, m.DirectOnly)
		return
	}
	s := p.session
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
	case "offer", "answer":
		if (!s.relay || s.directOnly) && strings.Contains(strings.ToLower(m.SDP), " typ relay") {
			p.fail("relay_denied")
			return
		}
		if !s.ready || (m.Type == "offer" && p != s.web) || (m.Type == "answer" && (p != s.phone || !s.offered)) || len(m.SDP) > 96*1024 || !strings.HasPrefix(m.SDP, "v=0") {
			p.fail("invalid_sdp")
			return
		}
		if m.Type == "offer" {
			s.offered = true
		}
		fwd["sdp"] = m.SDP
	case "candidate":
		c := m.Candidate
		if c == nil || len(c.Candidate) > 4096 || (c.Candidate != "" && !strings.HasPrefix(c.Candidate, "candidate:")) || (c.Mid != nil && len(*c.Mid) > 64) {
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
			case "wake_failed", "local_unlock_required", "wake_timeout":
				reason = m.Reason
			}
		}
		h.end(s, reason)
		return
	default:
		p.fail("unsupported_message")
		return
	}
	to.send(fwd)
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
	p := &peer{out: make(chan any, 80), done: make(chan struct{})}
	if token := bearer(r); token != "" {
		id, e := a.store.device(token)
		if e != nil {
			fault(w, 401, "unauthorized")
			return
		}
		p.device = id
	} else {
		token := browser(r)
		if token == "" || r.Header.Get("Origin") != a.cfg.origin {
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
	up := websocket.Upgrader{HandshakeTimeout: 5 * time.Second, CheckOrigin: func(r *http.Request) bool { o := r.Header.Get("Origin"); return o == "" || o == a.cfg.origin }}
	conn, e := up.Upgrade(w, r, nil)
	if e != nil {
		h.mu.Lock()
		h.peers--
		h.mu.Unlock()
		return
	}
	p.conn = conn
	h.attach(p)
	defer h.detach(p)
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
				if conn.WriteJSON(v) != nil {
					p.close()
					return
				}
			case <-t.C:
				h.check(p)
				if conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)) != nil {
					p.close()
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
			return
		}
		renew()
		if time.Since(start) > time.Minute {
			start = time.Now()
			count = 0
		}
		count++
		if kind != websocket.TextMessage || count > 720 {
			return
		}
		h.handle(p, raw)
	}
}
