package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/pion/logging"
	"github.com/pion/transport/v4/vnet"
	"github.com/pion/turn/v4"
	"golang.org/x/time/rate"
)

type dispatchQueue struct {
	net.Listener
	incoming chan net.Conn
	done     chan struct{}
	once     sync.Once
}

func (q *dispatchQueue) Accept() (net.Conn, error) {
	select {
	case <-q.done:
		return nil, net.ErrClosed
	case c := <-q.incoming:
		return c, nil
	}
}
func (q *dispatchQueue) Close() error { q.once.Do(func() { close(q.done) }); return nil }

type replayConn struct {
	net.Conn
	reader *bufio.Reader
}

func (c *replayConn) Read(b []byte) (int, error) { return c.reader.Read(b) }

type pacedConn struct {
	net.Conn
	budget *rate.Limiter
	ctx    context.Context
	cancel context.CancelFunc
}

func (c *pacedConn) Close() error { c.cancel(); return c.Conn.Close() }
func (c *pacedConn) Write(b []byte) (int, error) {
	total := 0
	for len(b) > 0 {
		n := min(len(b), 8192)
		if err := c.budget.WaitN(c.ctx, n); err != nil {
			return total, err
		}
		w, err := c.Conn.Write(b[:n])
		total += w
		if err != nil {
			return total, err
		}
		b = b[w:]
	}
	return total, nil
}

func serveShared(srv *http.Server, c config) error {
	cert, err := tls.LoadX509KeyPair(c.cert, c.key)
	if err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", c.listen)
	if err != nil {
		return err
	}
	return serveSharedListener(srv, c, cert, listener)
}

func serveSharedListener(srv *http.Server, c config, cert tls.Certificate, listener net.Listener) error {
	ip := c.sharedRelayIP
	defer listener.Close()
	budget := rate.NewLimiter(460000, 16384)
	webQueue := &dispatchQueue{Listener: listener, incoming: make(chan net.Conn, 16), done: make(chan struct{})}
	turnQueue := &dispatchQueue{Listener: listener, incoming: make(chan net.Conn, 16), done: make(chan struct{})}
	defer webQueue.Close()
	logs := logging.NewDefaultLoggerFactory()
	logs.DefaultLogLevel = logging.LogLevelDisabled
	networkCIDR := (&net.IPNet{IP: ip.Mask(net.CIDRMask(24, 32)), Mask: net.CIDRMask(24, 32)}).String()
	router, err := vnet.NewRouter(&vnet.RouterConfig{CIDR: networkCIDR, QueueSize: 256, LoggerFactory: logs})
	if err != nil {
		return err
	}
	network, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{ip.String()}})
	if err != nil {
		return err
	}
	if err = router.AddNet(network); err != nil {
		return err
	}
	if err = router.Start(); err != nil {
		return err
	}
	defer router.Stop()
	// All peer packets remain on this process's virtual network. Both endpoints reach it through TLS.
	generator := &turn.RelayAddressGeneratorPortRange{RelayAddress: ip, Address: ip.String(), MinPort: 49170, MaxPort: 49181, Net: network}
	observed := &turnDiagnostics{RelayAddressGenerator: generator}
	turnServer, err := turn.NewServer(turn.ServerConfig{
		Realm: c.host, LoggerFactory: logs, AuthHandler: turn.LongTermTURNRESTAuthHandler(c.turnSecret, logs.NewLogger("auth")),
		EventHandler:    turn.EventHandler{OnAllocationCreated: observed.allocated},
		ListenerConfigs: []turn.ListenerConfig{{Listener: turnQueue, RelayAddressGenerator: observed, PermissionHandler: func(_ net.Addr, peer net.IP) bool { return peer.Equal(ip) }}},
	})
	if err != nil {
		return err
	}
	defer turnServer.Close()
	var certificate atomic.Pointer[tls.Certificate]
	certificate.Store(&cert)
	tlsConfig := &tls.Config{GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
		return certificate.Load(), nil
	}, MinVersion: tls.VersionTLS12, NextProtos: []string{"http/1.1", "stun.turn", "stun.nat-discovery"}}
	if c.cert != "" {
		reload := make(chan os.Signal, 1)
		stop := make(chan struct{})
		signal.Notify(reload, syscall.SIGHUP)
		defer signal.Stop(reload)
		defer close(stop)
		go func() {
			for {
				select {
				case <-stop:
					return
				case <-reload:
					next, err := tls.LoadX509KeyPair(c.cert, c.key)
					if err != nil {
						log.Print("event=tls_reload_failed")
						continue
					}
					certificate.Store(&next)
					log.Print("event=tls_reloaded")
				}
			}
		}()
	}
	ready := make(chan error, 1)
	go func() { ready <- srv.Serve(webQueue); listener.Close() }()
	slots := make(chan struct{}, 48)
	for {
		raw, err := listener.Accept()
		if err != nil {
			select {
			case serveErr := <-ready:
				return serveErr
			default:
			}
			return err
		}
		select {
		case err := <-ready:
			raw.Close()
			return err
		default:
		}
		select {
		case slots <- struct{}{}:
		default:
			raw.Close()
			continue
		}
		go func() {
			ctx, cancel := context.WithCancel(context.Background())
			var free sync.Once
			release := func() { cancel(); free.Do(func() { <-slots }) }
			secure := tls.Server(&pacedConn{raw, budget, ctx, release}, tlsConfig)
			secure.SetDeadline(time.Now().Add(8 * time.Second))
			reader := bufio.NewReader(secure)
			first, err := reader.Peek(1)
			if err != nil {
				secure.Close()
				return
			}
			q := webQueue
			if first[0] < 4 {
				q = turnQueue
			}
			secure.SetDeadline(time.Time{})
			conn := &replayConn{secure, reader}
			select {
			case q.incoming <- conn:
			default:
				conn.Close()
			}
		}()
	}
}
