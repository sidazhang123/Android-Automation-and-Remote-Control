// 首次强制中继协商：让手机尽早准备本地 answer，但仅在匹配的双向中继候选就绪后通知浏览器。
package main

import (
	"strconv"
	"strings"
	"time"
)

type iceCandidate struct {
	Candidate string  `json:"candidate"`
	Mid       *string `json:"sdpMid,omitempty"`
	Index     *uint16 `json:"sdpMLineIndex,omitempty"`
	Ufrag     *string `json:"usernameFragment,omitempty"`
}

type mediaSection struct {
	lines      []string
	mid, ufrag string
	active     bool
}
type gateSDP struct {
	header  []string
	media   []mediaSection
	bundles map[string]string
}
type gatePeer struct {
	desc       *gateSDP
	candidates []iceCandidate
}
type relayGate struct {
	web, phone gatePeer
	offerSent  bool
	timer      *time.Timer
}

// splitGateSDP 保留原有 SDP 行和顺序，分离媒体段 ICE 属性；每一项都带原 m-line 和 MID。
func splitGateSDP(raw string) (*gateSDP, []iceCandidate, bool) {
	d := &gateSDP{bundles: map[string]string{}}
	var candidates []iceCandidate
	sessionUfrag := ""
	for line := range strings.SplitSeq(strings.TrimRight(raw, "\r\n"), "\n") {
		line = strings.TrimSuffix(line, "\r")
		if strings.ContainsAny(line, "\r\x00") {
			return nil, nil, false
		}
		if strings.HasPrefix(line, "m=") {
			fields := strings.Fields(line)
			if len(fields) < 3 || len(d.media) >= 64 {
				return nil, nil, false
			}
			d.media = append(d.media, mediaSection{active: fields[1] != "0", ufrag: sessionUfrag})
		}
		n := len(d.media) - 1
		if n < 0 {
			if strings.HasPrefix(line, "a=candidate:") || line == "a=end-of-candidates" {
				return nil, nil, false
			}
			if value, ok := strings.CutPrefix(line, "a=ice-ufrag:"); ok {
				sessionUfrag = value
			}
			if value, ok := strings.CutPrefix(line, "a=group:BUNDLE "); ok {
				mids := strings.Fields(value)
				for _, m := range mids {
					d.bundles[m] = mids[0]
				}
			}
			d.header = append(d.header, line)
			continue
		}
		sec := &d.media[n]
		if value, ok := strings.CutPrefix(line, "a=mid:"); ok {
			sec.mid = value
		}
		if value, ok := strings.CutPrefix(line, "a=ice-ufrag:"); ok {
			sec.ufrag = value
		}
		if strings.HasPrefix(line, "a=candidate:") || line == "a=end-of-candidates" {
			value := ""
			if line != "a=end-of-candidates" {
				value = line[2:]
			}
			if len(candidates) >= 48 || len(value) > 4096 {
				return nil, nil, false
			}
			index := uint16(n)
			candidates = append(candidates, iceCandidate{Candidate: value, Index: &index})
		} else {
			sec.lines = append(sec.lines, line)
		}
	}
	for i := range candidates {
		m := d.media[*candidates[i].Index].mid
		if m != "" {
			candidates[i].Mid = &m
		}
	}
	return d, candidates, len(d.media) > 0
}

// render 对合法的目标媒体段追加一个候选，保留其他属性、媒体方向和 BUNDLE 分组。
func (d *gateSDP) render(index int, candidate string) string {
	var b strings.Builder
	for _, line := range d.header {
		b.WriteString(line)
		b.WriteString("\r\n")
	}
	for n, sec := range d.media {
		for _, line := range sec.lines {
			b.WriteString(line)
			b.WriteString("\r\n")
		}
		if index == n {
			b.WriteString("a=")
			b.WriteString(candidate)
			b.WriteString("\r\n")
		}
	}
	return b.String()
}

// section 按 MID 与 m-line 解析候选，两者同时提供必须指向同一段；拒绝过期 ICE 凭据。
func (d *gateSDP) section(c iceCandidate) int {
	if d == nil {
		return -1
	}
	n := -1
	if c.Index != nil {
		n = int(*c.Index)
	}
	if c.Mid != nil {
		match := -1
		for i, sec := range d.media {
			if sec.mid == *c.Mid {
				match = i
				break
			}
		}
		if match < 0 || n >= 0 && n != match {
			return -1
		}
		n = match
	}
	if n < 0 && len(d.media) == 1 {
		n = 0
	}
	if n < 0 || n >= len(d.media) || !d.media[n].active {
		return -1
	}
	ufrag := d.media[n].ufrag
	if c.Ufrag != nil && *c.Ufrag != ufrag {
		return -1
	}
	f := strings.Fields(c.Candidate)
	for i := 8; i+1 < len(f); i += 2 {
		if f[i] == "ufrag" && f[i+1] != ufrag {
			return -1
		}
	}
	return n
}

// usableRelay 只用 ICE component 1、有效传输和端口的 relay 作为放行依据。
func usableRelay(candidate string) bool {
	if !relayCandidate(candidate) {
		return false
	}
	f := strings.Fields(candidate)
	_, priorityErr := strconv.ParseUint(f[3], 10, 32)
	port, err := strconv.ParseUint(f[5], 10, 16)
	return err == nil && port != 0 && priorityErr == nil && len(f[0]) > len("candidate:") && f[1] == "1" && (strings.EqualFold(f[2], "udp") || strings.EqualFold(f[2], "tcp"))
}

// add 限制单端缓冲区，重复上报的同一段、同一代候选只保存一次。
func (p *gatePeer) add(c iceCandidate) bool {
	n := p.desc.section(c)
	for _, old := range p.candidates {
		if old.Candidate == c.Candidate && ((n >= 0 && p.desc.section(old) == n) || (equalOptional(old.Index, c.Index) && equalOptional(old.Mid, c.Mid) && equalOptional(old.Ufrag, c.Ufrag))) {
			return true
		}
	}
	if len(p.candidates) >= 48 {
		return false
	}
	p.candidates = append(p.candidates, c)
	return true
}

// equalOptional 保持字段缺失和提供空值可区分。
func equalOptional[T comparable](a, b *T) bool { return a == b || a != nil && b != nil && *a == *b }

// relayPair 只匹配已接受的同一媒体段，或 answer 明确协商到同一 ICE transport 的 BUNDLE 成员。
func (g *relayGate) relayPair() (int, int) {
	a := g.phone.desc
	type transport struct{ offerTag, answerTag, offerUfrag, answerUfrag string }
	group := func(i int) transport {
		o, p := g.web.desc.media[i], a.media[i]
		return transport{g.web.desc.bundles[o.mid], a.bundles[p.mid], o.ufrag, p.ufrag}
	}
	webSections := map[int]bool{}
	webGroups := map[transport]bool{}
	for _, w := range g.web.candidates {
		i := g.web.desc.section(w)
		if i >= 0 && i < len(a.media) && a.media[i].active && usableRelay(w.Candidate) {
			webSections[i] = true
			if key := group(i); key.offerTag != "" && key.answerTag != "" {
				webGroups[key] = true
			}
		}
	}
	for ci, c := range g.phone.candidates {
		to := a.section(c)
		if to >= 0 && usableRelay(c.Candidate) && (webSections[to] || webGroups[group(to)]) {
			return ci, to
		}
	}
	return -1, -1
}

// gateForward 将相同的结构化消息交给原有发送及匿名观测路径。
func (s *session) gateForward(from, to *peer, m in) {
	msg := message{"type": m.Type, "sessionId": s.id}
	if m.Type == "candidate" {
		msg["candidate"] = m.Candidate
	} else if m.Type != "ready" {
		msg["sdp"] = m.SDP
	}
	s.forward(to, from, msg, m)
}

// accept 由 hub 在短临界区调用；所有等待交给下一条信令，超时、失败和断开均随会话清理。
func (g *relayGate) accept(s *session, p *peer, m in) string {
	side := &g.web
	if p == s.phone {
		side = &g.phone
	}
	switch m.Type {
	case "ready":
		s.gateForward(s.phone, s.web, m)
	case "offer", "answer":
		if side.desc != nil {
			return "relay_gate_renegotiation"
		}
		desc, embedded, ok := splitGateSDP(m.SDP)
		if !ok {
			return "relay_gate_invalid_sdp"
		}
		if m.Type == "answer" && (!g.offerSent || len(desc.media) != len(g.web.desc.media)) {
			return "relay_gate_invalid_sdp"
		}
		if m.Type == "answer" {
			for i, v := range desc.media {
				if v.mid != g.web.desc.media[i].mid {
					return "relay_gate_invalid_sdp"
				}
			}
		}
		side.desc = desc
		for _, c := range embedded {
			if !side.add(c) {
				return "relay_gate_candidate_limit"
			}
		}
	case "candidate":
		if !side.add(*m.Candidate) {
			return "relay_gate_candidate_limit"
		}
	}
	if !g.offerSent && s.ready && g.web.desc != nil {
		s.gateForward(s.web, s.phone, in{Type: "offer", SDP: g.web.desc.render(-1, "")})
		g.offerSent = true
	}
	evidence := s.diag.endpoint(p == s.phone)
	if side.desc != nil {
		evidence.GateSDP = true
		if !evidence.GateRelay {
			for _, c := range side.candidates {
				if usableRelay(c.Candidate) && side.desc.section(c) >= 0 {
					evidence.GateRelay = true
					break
				}
			}
		}
	}
	if g.phone.desc == nil {
		return ""
	}
	ci, sec := g.relayPair()
	if ci < 0 {
		return ""
	}
	g.timer.Stop()
	s.gate = nil
	injected := g.phone.candidates[ci]
	s.gateForward(s.phone, s.web, in{Type: "answer", SDP: g.phone.desc.render(sec, injected.Candidate)})
	for _, c := range g.web.candidates {
		if g.web.desc.section(c) >= 0 {
			s.gateForward(s.web, s.phone, in{Type: "candidate", Candidate: &c})
		}
	}
	for i, c := range g.phone.candidates {
		if i != ci && g.phone.desc.section(c) >= 0 {
			s.gateForward(s.phone, s.web, in{Type: "candidate", Candidate: &c})
		}
	}
	return ""
}
