package main

// 在内置 TURN 的虚拟中继口记录分配结果和 STUN Binding 首次经过的方向。
// 地址只作为活跃套接字的内存索引，日志不含地址、凭据、事务 ID 或数据内容。
import (
	"encoding/binary"
	"log"
	"net"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/pion/turn/v4"
)

type turnDiagnostics struct {
	turn.RelayAddressGenerator
	sockets sync.Map
}

type turnIdentity struct {
	diag string
	side string
}

type observedRelaySocket struct {
	net.PacketConn
	owner    *turnDiagnostics
	key      string
	identity atomic.Pointer[turnIdentity]
	seen     [4]atomic.Bool
}

// 保留原生成器的选址和失败行为，仅包装成功分配的包连接。
func (d *turnDiagnostics) AllocatePacketConn(network string, port int) (net.PacketConn, net.Addr, error) {
	conn, addr, err := d.RelayAddressGenerator.AllocatePacketConn(network, port)
	if err != nil {
		return conn, addr, err
	}
	s := &observedRelaySocket{PacketConn: conn, owner: d, key: addr.String()}
	d.sockets.Store(s.key, s)
	return s, addr, nil
}

// 在 TURN 完成鉴权和分配之后，从服务端签发的用户名取出会话和端角色。
func (d *turnDiagnostics) allocated(_, _ net.Addr, _, user, _ string, relay net.Addr, _ int) {
	parts := strings.Split(user, ":")
	if len(parts) != 3 || parts[1] == "" || (parts[2] != "web" && parts[2] != "phone") {
		return
	}
	entry, ok := d.sockets.Load(relay.String())
	if !ok {
		return
	}
	id := &turnIdentity{diag: relayDiagID(parts[1]), side: parts[2]}
	entry.(*observedRelaySocket).identity.Store(id)
	log.Printf("event=turn_path diag=%s side=%s stage=allocated", id.diag, id.side)
}

var turnProbeStages = [...]string{"request-from-client", "response-from-client", "request-at-peer-relay", "response-at-peer-relay"}

// 只判定固定 STUN 包头与已声明长度。媒体包、DTLS 及其他方法直接通过。
func (s *observedRelaySocket) observe(p []byte, atPeer bool) {
	if len(p) < 20 || (p[0] != 0 && p[0] != 1) || p[1] != 1 || binary.BigEndian.Uint32(p[4:8]) != 0x2112a442 ||
		len(p)%4 != 0 || int(binary.BigEndian.Uint16(p[2:4])) != len(p)-20 {
		return
	}
	stage := int(p[0])
	if atPeer {
		stage += 2
	}
	id := s.identity.Load()
	if id != nil && s.seen[stage].CompareAndSwap(false, true) {
		log.Printf("event=turn_path diag=%s side=%s stage=%s", id.diag, id.side, turnProbeStages[stage])
	}
}

// WriteTo 成功代表本端发来的数据已写入 TURN 虚拟网络。
func (s *observedRelaySocket) WriteTo(p []byte, dst net.Addr) (int, error) {
	n, err := s.PacketConn.WriteTo(p, dst)
	if err == nil && n == len(p) {
		s.observe(p, false)
	}
	return n, err
}

// ReadFrom 表示数据已经到达该端的中继口，端上实际收到由客户端统计确认。
func (s *observedRelaySocket) ReadFrom(p []byte) (int, net.Addr, error) {
	n, addr, err := s.PacketConn.ReadFrom(p)
	if n > 0 {
		s.observe(p[:n], true)
	}
	return n, addr, err
}

// 删除本次分配的索引，保护端口复用后新分配的记录。
func (s *observedRelaySocket) Close() error {
	s.owner.sockets.CompareAndDelete(s.key, s)
	return s.PacketConn.Close()
}
