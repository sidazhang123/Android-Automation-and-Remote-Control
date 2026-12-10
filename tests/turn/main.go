// Isolated TURN integration fixture. All listeners, allocations and allowed peers are loopback only.
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"os/signal"
	"strconv"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/pion/logging"
	"github.com/pion/turn/v4"
)

type tally struct {
	in  atomic.Int64
	out atomic.Int64
}

type counted struct {
	net.PacketConn
	*tally
}

type countedListener struct {
	net.Listener
	*tally
}

type countedStream struct {
	net.Conn
	*tally
}

func (l *countedListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return &countedStream{c, l.tally}, nil
}
func (c *countedStream) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	c.in.Add(int64(n))
	return n, err
}
func (c *countedStream) Write(b []byte) (int, error) {
	n, err := c.Conn.Write(b)
	c.out.Add(int64(n))
	return n, err
}

func (c *counted) ReadFrom(b []byte) (int, net.Addr, error) {
	n, a, err := c.PacketConn.ReadFrom(b)
	c.in.Add(int64(n))
	return n, a, err
}
func (c *counted) WriteTo(b []byte, a net.Addr) (int, error) {
	n, err := c.PacketConn.WriteTo(b, a)
	c.out.Add(int64(n))
	return n, err
}

func main() {
	secret := os.Getenv("RC_TEST_TURN_SECRET")
	if len(secret) < 32 {
		panic("expected a one-run TURN REST secret")
	}
	auth := turn.LongTermTURNRESTAuthHandler(secret, logging.NewDefaultLoggerFactory().NewLogger("test"))
	config := turn.ServerConfig{Realm: "local-integration", AuthHandler: auth}
	permissions := func(_ net.Addr, peer net.IP) bool { return peer.To4() != nil && peer.IsLoopback() }
	generator := &turn.RelayAddressGeneratorStatic{RelayAddress: net.IPv4(127, 0, 0, 1), Address: "127.0.0.1"}
	counts := new(tally)
	var port int
	if value := os.Getenv("RC_TEST_TURN_TCP_PORT"); value != "" {
		p, err := strconv.Atoi(value)
		if err != nil || p < 0 || p > 65535 {
			panic("invalid loopback TCP port")
		}
		l, err := net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(p)))
		if err != nil {
			panic(err)
		}
		config.ListenerConfigs = []turn.ListenerConfig{{Listener: &countedListener{l, counts}, PermissionHandler: permissions, RelayAddressGenerator: generator}}
		port = l.Addr().(*net.TCPAddr).Port
	} else {
		udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			panic(err)
		}
		config.PacketConnConfigs = []turn.PacketConnConfig{{PacketConn: &counted{udp, counts}, PermissionHandler: permissions, RelayAddressGenerator: generator}}
		port = udp.LocalAddr().(*net.UDPAddr).Port
	}
	server, err := turn.NewServer(config)
	if err != nil {
		panic(err)
	}
	defer server.Close()
	fmt.Println(port)
	stats := func() {
		_ = json.NewEncoder(os.Stdout).Encode(map[string]int64{"rx_bytes": counts.in.Load(), "tx_bytes": counts.out.Load()})
	}
	if os.Getenv("RC_TEST_TURN_BACKGROUND") == "1" {
		stop := make(chan os.Signal, 1)
		signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
		defer signal.Stop(stop)
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		var last int64
		for {
			select {
			case <-stop:
				stats()
				return
			case <-ticker.C:
				total := counts.in.Load() + counts.out.Load()
				if total != last {
					stats()
					last = total
				}
			}
		}
	}
	scanner := bufio.NewScanner(os.Stdin)
	for scanner.Scan() {
		if scanner.Text() == "stats" {
			stats()
		}
	}
}
