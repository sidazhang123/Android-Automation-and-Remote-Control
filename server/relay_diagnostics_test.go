// 验证真实中继候选和分端诊断的相关性，缺少数据时保持未知，输出不带私密信息。
package main

import (
	"strings"
	"testing"
)

// TestRelayDiagnosticsThroughSignaling 使用正常信令路径核对自报值、真实 SDP、候选和会话隔离。
func TestRelayDiagnosticsThroughSignaling(t *testing.T) {
	f := setup(t)
	id, token, owner := f.pair()
	phone, web := f.ws(token, ""), f.ws("", owner)
	send(t, web, message{"type": "connect", "deviceId": id, "relayOnly": true})
	sid := recv(t, web, "session")["sessionId"].(string)
	recv(t, phone, "session")
	send(t, phone, message{"type": "ready", "sessionId": sid})
	recv(t, phone, "relay")
	recv(t, web, "ready")
	candidate := "candidate:1 1 UDP 123 192.0.2.45 6001 typ relay raddr 10.0.0.25 rport 6000"
	send(t, web, message{"type": "offer", "sessionId": sid, "sdp": "v=0\r\na=" + candidate + "\r\n"})
	recv(t, phone, "offer")
	send(t, phone, message{"type": "candidate", "sessionId": sid, "candidate": message{"candidate": candidate}})
	recv(t, web, "candidate")
	for _, msg := range []message{
		{"type": "relay-diag", "sessionId": "old", "stage": "first-frame", "value": 1},
		{"type": "relay-diag", "sessionId": sid, "stage": "injected-field", "value": 1},
		{"type": "relay-diag", "sessionId": sid, "stage": "check-received", "value": -1},
		{"type": "relay-diag", "sessionId": sid, "stage": "response-sent", "value": 90000},
		{"type": "relay-diag", "sessionId": sid, "stage": "check-sent", "value": 4},
		{"type": "relay-diag", "sessionId": sid, "stage": "check-sent", "value": 4},
		{"type": "relay-diag", "sessionId": sid, "stage": "response-received", "value": 0},
	} {
		send(t, web, msg)
	}
	send(t, phone, message{"type": "relay-diag", "sessionId": sid, "stage": "candidate-error", "value": 701})
	send(t, phone, message{"type": "ping"})
	recv(t, phone, "pong")
	send(t, web, message{"type": "ping"})
	recv(t, web, "pong")
	f.a.hub.mu.Lock()
	defer f.a.hub.mu.Unlock()
	s := f.a.hub.active[id]
	if !s.diag.web.Embedded || s.diag.web.Trickle || !s.diag.phone.Trickle || !s.diag.web.SDP {
		t.Fatal("server observation mixed peer direction or candidate source")
	}
	if s.diag.web.updates != 2 || s.diag.phone.updates != 1 || s.diag.phone.Stages["candidate-error"] != 701 {
		t.Fatal("unexpected duplicate, missing, invalid or misattributed stage")
	}
	if _, seen := s.diag.web.Stages["response-received"]; !seen {
		t.Fatal("measured zero became unavailable")
	}
	line := s.relaySummary("peer_ended")
	if !strings.Contains(line, "outcome=relay_checks_sent_no_positive_response_observed") || !strings.Contains(line, relayDiagID(sid)) {
		t.Fatal("incomplete evidence summary")
	}
	for _, private := range []string{sid, id, owner, token, candidate, "192.0.2.", "10.0.0.", "injected-field"} {
		if strings.Contains(line, private) {
			t.Fatal("private value in diagnostic log")
		}
	}
}

// TestRelayEvidenceLimits 测试计数上限和无候选时能说到哪一步，避免把猜测记录成失败原因。
func TestRelayEvidenceLimits(t *testing.T) {
	s := session{}
	if s.relayOutcome() != "insufficient_evidence" {
		t.Fatal("missing diagnostics became a diagnosis")
	}
	d := &s.diag.web
	d.report("gather-done", 1)
	if s.relayOutcome() != "web_gather_completed_no_local_relay_observed" {
		t.Fatal("missing gather observation")
	}
	for i := 0; i < 1000; i++ {
		d.report("check-sent", i)
	}
	if d.updates != 96 || len(d.Stages) != 2 {
		t.Fatal("unbounded diagnostic storage or work")
	}
	if relayCandidate("candidate:1 1 UDP 42 host 5000 typ host extension typ relay") || sdpRelayCandidate("v=0\na=x-candidate:1 1 UDP 42 host 5000 typ relay") {
		t.Fatal("unrelated field counted as relay")
	}
}
