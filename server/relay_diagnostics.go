// 仅保留受控数值和服务器实际见到的中继协商里程碑。诊断随会话释放，不记录候选地址或凭据。
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

// relayDiagID 生成日志用短码；该短码不能用来寻址会话、连接设备或生成中继凭据。
func relayDiagID(sessionID string) string {
	sum := sha256.Sum256([]byte(sessionID))
	return hex.EncodeToString(sum[:6])
}

// 计数未提供时不序列化，保留“未观察”和“实际观察值为零”的区别。
type relayEndpoint struct {
	GateSDP   bool              `json:"gateSdpReceived,omitempty"`
	GateRelay bool              `json:"gateRelayReceived,omitempty"`
	SDP       bool              `json:"sdpQueued"`
	Embedded  bool              `json:"sdpRelayQueued"`
	Trickle   bool              `json:"trickleRelayQueued"`
	Stages    map[string]uint16 `json:"reported,omitempty"`
	updates   int
}

type relayDiagnostics struct{ web, phone relayEndpoint }

// endpoint 根据已鉴权的 WebSocket 所属身份返回端点，调用方在 hub 锁内持有会话。
func (d *relayDiagnostics) endpoint(phone bool) *relayEndpoint {
	if phone {
		return &d.phone
	}
	return &d.web
}

// report 仅接收已定义的枚举/非负整数。重复报告及回绕的旧计数不累加。
func (d *relayEndpoint) report(stage string, value int) {
	if value < 0 || value > 65535 || d.updates >= 96 {
		return
	}
	switch stage {
	case "web-start-issue":
		if value < 1 || value > 6 || d.Stages[stage] != 0 {
			return
		}
	case "gather-done", "local-done", "ice-checking", "ice-failed", "ice-connected", "control-open", "first-frame", "pair-succeeded":
		if value != 1 {
			return
		}
	case "pair-stats":
		if value > 1 {
			return
		}
	case "local-relay", "remote-relay", "candidate-error", "media-warm-ms", "check-sent", "check-received", "response-received", "response-sent":
	default:
		return
	}
	current, present := d.Stages[stage]
	if present && (uint16(value) == current || (uint16(value) < current && stage != "candidate-error")) {
		return
	}
	if d.Stages == nil {
		d.Stages = make(map[string]uint16)
	}
	d.Stages[stage] = uint16(value)
	d.updates++
}

// relayCandidate 只解析候选行固定的类型字段。既不保留也不输出候选内容。
func relayCandidate(line string) bool {
	field := strings.Fields(line)
	return len(field) >= 8 && strings.HasPrefix(field[0], "candidate:") && strings.EqualFold(field[6], "typ") && strings.EqualFold(field[7], "relay")
}

// sdpRelayCandidate 同时覆盖一次性 SDP 里的候选，忽略普通 SDP 属性或日志文本中的类似字样。
func sdpRelayCandidate(sdp string) bool {
	for line := range strings.SplitSeq(sdp, "\n") {
		if candidate, ok := strings.CutPrefix(line, "a=candidate:"); ok && relayCandidate("candidate:"+candidate) {
			return true
		}
	}
	return false
}

// candidateSeen 记录信令已入对端发送队列或本端实际报告了本地中继候选。
func (d *relayEndpoint) candidateSeen() bool {
	return d.GateRelay || d.Embedded || d.Trickle || d.Stages["local-relay"] > 0
}

// outcome 描述可定位到的最深里程碑；缺少报告不等同于分配失败或 UDP 丢包。
func (s *session) relayOutcome() string {
	w, p := &s.diag.web, &s.diag.phone
	switch {
	case w.Stages["first-frame"] > 0 && w.Stages["control-open"] > 0:
		return "browser_presented_frame_and_control"
	case w.Stages["control-open"] > 0 || p.Stages["control-open"] > 0:
		return "control_channel_open_reported"
	case w.Stages["pair-succeeded"] > 0 || p.Stages["pair-succeeded"] > 0:
		return "relay_candidate_pair_succeeded_reported"
	case w.Stages["response-received"] > 0 || p.Stages["response-received"] > 0:
		return "relay_check_response_reported"
	case w.Stages["check-sent"] > 0 || p.Stages["check-sent"] > 0:
		return "relay_checks_sent_no_positive_response_observed"
	case w.candidateSeen() && p.candidateSeen():
		return "both_local_relay_candidates_observed"
	case w.Stages["gather-done"] > 0 && !w.candidateSeen():
		return "web_gather_completed_no_local_relay_observed"
	case p.Stages["gather-done"] > 0 && !p.candidateSeen():
		return "phone_gather_completed_no_local_relay_observed"
	default:
		return "insufficient_evidence"
	}
}

// relaySummary 在结束时仅输出一次，分端展示已观察事实。自动模式下获得 TURN 凭据不代表实际选择了中继。
func (s *session) relaySummary(reason string) string {
	web, _ := json.Marshal(&s.diag.web)
	phone, _ := json.Marshal(&s.diag.phone)
	return fmt.Sprintf("event=relay_summary diag=%s relayOnly=%t durationMs=%d reason=%s outcome=%s%s web=%s phone=%s",
		relayDiagID(s.id), s.relayOnly, time.Since(s.started).Milliseconds(), reason, s.relayOutcome(), s.firstEnd.suffix(), web, phone)
}
