// 只记录服务端首次观察到的结束来源、固定原因码及 WebSocket 关闭码，忽略自由文本。
package main

import (
	"errors"
	"fmt"
	"io"
	"net"
	"time"

	"github.com/gorilla/websocket"
)

type endObservation struct {
	actor, leg, cause string
	code              int
	at                time.Time
}

// suffix 不写客户端 close 文本或错误详情。leg 指明发生读写的那一条信令连接。
func (e endObservation) suffix() string {
	return fmt.Sprintf(" endActor=%s endLeg=%s endCause=%s wsCode=%d", e.actor, e.leg, e.cause, e.code)
}

// role 以经过认证的 WebSocket 身份决定端点角色。
func (p *peer) role() string {
	if p.device != "" {
		return "phone"
	}
	return "web"
}

// observed 标记测到事件的本机时间；EOF 等传输结果只能归属于观察到它的连接。
func (p *peer) observed(actor, cause string, code int) endObservation {
	return endObservation{actor: actor, leg: p.role(), cause: cause, code: code, at: time.Now()}
}

// note 读写两个 goroutine 可能先后发现同一次断开，以首个事件为准。
func (p *peer) note(e endObservation) { p.terminal.CompareAndSwap(nil, &e) }

// stop 先记录传输原因再关闭底层连接，后续清理产生的读错误无法覆盖该原因。
func (p *peer) stop(e endObservation) { p.note(e); p.close() }

// transportCause 将底层错误映射为固定类型，不输出 socket 地址。
func transportCause(err error, write bool) string {
	var n net.Error
	if errors.As(err, &n) && n.Timeout() {
		if write {
			return "ws_write_deadline"
		}
		return "ws_read_deadline"
	}
	if write {
		return "ws_write_error"
	}
	if errors.Is(err, websocket.ErrReadLimit) {
		return "ws_read_limit"
	}
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return "ws_eof"
	}
	return "ws_read_error"
}

// readFailure 记录远端关闭帧或无关闭帧的 EOF，超时和超限记录在服务端。
func (p *peer) readFailure(err error) endObservation {
	var closeError *websocket.CloseError
	if errors.As(err, &closeError) {
		cause := "ws_close"
		if closeError.Code == websocket.CloseAbnormalClosure {
			cause = "ws_abnormal_close"
			if closeError.Text == io.ErrUnexpectedEOF.Error() {
				cause = "ws_eof"
			}
		}
		return p.observed(p.role(), cause, closeError.Code)
	}
	cause := transportCause(err, false)
	actor := p.role()
	if cause == "ws_read_deadline" || cause == "ws_read_limit" {
		actor = "server"
	}
	return p.observed(actor, cause, 0)
}

// endCause 只接受当前端点自己的固定应用原因；旧客户端的通用结束也有明确类别。
func (p *peer) endCause(reason string) string {
	if p.device == "" {
		switch reason {
		case "browser ended":
			return "web_legacy_end"
		case "reconnect":
			return "web_legacy_reconnect"
		case "web_user_disconnect", "web_switch_device", "web_pagehide", "web_relay_deadline", "web_signal_error", "web_signal_closed", "web_signal_heartbeat", "web_signal_timeout", "web_control_closed", "web_ice_failed", "web_network_change", "web_media_timeout", "web_video_recover", "web_remote_end", "web_auth_revoked", "web_shutdown", "web_reconnect_limit", "web_unsupported", "web_other":
			return reason
		}
	} else {
		switch reason {
		case "wake_failed", "wake_timeout", "local_unlock_required", "capture_permission", "capture_bind", "capture_mirror", "device_unavailable", "local_permission", "control_closed", "control_timeout", "ice_failed", "media_disconnected", "sdp_failed", "turn_configuration_failed", "encoder_failed", "capture_stopped", "input_overflow", "device_session_failed", "device_stopped":
			return reason
		case "device-unavailable":
			return "device_unavailable"
		case "local-permission", "authorization-ended":
			return "local_permission"
		}
	}
	return "app_end_unclassified"
}
