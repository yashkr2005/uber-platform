// Package server runs the gateway's servers and stops them cleanly.
//
//   - public (WS_PORT, 8090): the apps' WebSockets, reached through Envoy only.
//   - admin (ADMIN_PORT, 8091): /healthz and /readyz for Kubernetes,
//     /metrics for Prometheus. Envoy never routes to it, so nobody outside
//     the cluster sees pod state.
//   - gRPC (GRPC_PORT, 9090): core-platform's calls; not for the apps either.
//
// On SIGTERM (a deploy, a scale-down) the pod does not just die: Kubernetes
// keeps sending new connections for a few seconds after it decides to stop a
// pod, because the endpoint list takes time to update everywhere. So:
//
//  1. /readyz turns 503: load balancers stop picking this pod.
//  2. Wait DRAIN_DELAY (5 s) while still serving, until they have noticed.
//  3. Stop accepting, let in-flight requests finish within SHUTDOWN_TIMEOUT.
//     At the same time OnShutdown runs: WebSockets are not requests (they
//     were taken over from net/http), so the socket hub moves the apps to
//     other pods itself, one after the other.
//     The gRPC port stays open meanwhile: core-platform hears that a user is
//     gone instead of getting no answer.
//  4. Exit. Anything still running after the timeout is cut off.
package server

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	stdlog "log"
	"log/slog"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/config"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/httpx"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// ErrShutdownTimeout: in-flight work outlived SHUTDOWN_TIMEOUT and was cut off.
var ErrShutdownTimeout = errors.New("shutdown timed out; open connections were closed")

// Options plugs the gateway's features into the servers.
type Options struct {
	// Routes adds endpoints to the public port (Day 11: /ws/connect).
	Routes func(mux *http.ServeMux)
	// Ready is an extra condition for /readyz (Day 11: signing keys loaded,
	// or no one could log in).
	Ready func() bool
	// OnShutdown runs alongside the HTTP shutdown, with its deadline
	// (Day 11: close every socket with 1001 "going away").
	OnShutdown func(ctx context.Context) error
	// Metrics serves /metrics on the admin port, for Prometheus.
	Metrics http.Handler
	// GRPC answers core-platform's calls (nil: no gRPC port).
	GRPC GRPCServer
	// TLS for the public port: only Envoy may use it. (The gRPC server has its own.)
	TLS *tls.Config
}

// GRPCServer is rpc.Server.
type GRPCServer interface {
	Serve(net.Listener) error
	// Shutdown lets running calls finish until ctx ends; Serve then returns nil.
	Shutdown(ctx context.Context) error
}

// Server holds the servers. Create it with New, bind with Listen, then Run.
type Server struct {
	cfg      config.Config
	opts     Options
	log      *slog.Logger
	public   *http.Server
	admin    *http.Server
	publicLn net.Listener
	adminLn  net.Listener
	grpcLn   net.Listener
	ready    atomic.Bool
}

// New builds the HTTP servers. Paths not added by opts.Routes answer 404
// problem+json.
func New(cfg config.Config, log *slog.Logger, opts Options) *Server {
	s := &Server{cfg: cfg, opts: opts, log: log}
	errorLog := stdlog.New(&serverLog{log: log, handshakes: logging.NewThrottle(handshakeLogEvery)}, "", 0)

	mux := http.NewServeMux()
	mux.HandleFunc("/", httpx.NotFound)
	if opts.Routes != nil {
		opts.Routes(mux)
	}
	s.public = &http.Server{
		Handler: httpx.Middleware(log, mux),
		// Slow-client limits: a client that sends its headers or body a
		// byte at a time is cut off instead of holding a goroutine forever.
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		// Longer than Envoy's 60 s idle timeout for its connections to this
		// pod, so Envoy always closes an idle connection first. If the
		// gateway closed first, Envoy could send a request down a connection
		// at the moment it closes, and the app would get a random 503.
		IdleTimeout: 75 * time.Second,
		// An access token is ~1 KB; 32 KB of headers is plenty.
		MaxHeaderBytes: 32 << 10,
		ErrorLog:       errorLog,
	}

	admin := http.NewServeMux()
	admin.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		// Liveness: the process answers. Never depends on Redis or Kafka,
		// or one outage would make Kubernetes restart every pod at once.
		probe(w, http.StatusOK, "UP")
	})
	admin.HandleFunc("GET /readyz", func(w http.ResponseWriter, _ *http.Request) {
		if s.ready.Load() && (s.opts.Ready == nil || s.opts.Ready()) {
			probe(w, http.StatusOK, "READY")
		} else {
			probe(w, http.StatusServiceUnavailable, "NOT_READY")
		}
	})
	if opts.Metrics != nil {
		admin.Handle("GET /metrics", opts.Metrics)
	}
	s.admin = &http.Server{
		Handler:           admin,
		ReadHeaderTimeout: 2 * time.Second,
		ReadTimeout:       5 * time.Second,
		WriteTimeout:      5 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    8 << 10,
		ErrorLog:          errorLog,
	}
	return s
}

// handshakeLogEvery: failed handshakes write one line in this time.
const handshakeLogEvery = 10 * time.Second

// serverLog writes net/http's own errors as JSON. When a whole city reconnects,
// thousands of handshakes are given up half-way; one line per phone would cost
// time that the others need.
type serverLog struct {
	log        *slog.Logger
	handshakes *logging.Throttle
}

func (l *serverLog) Write(line []byte) (int, error) {
	message := strings.TrimSpace(string(line))
	if !strings.Contains(message, "TLS handshake error") {
		l.log.Warn(message)
	} else if ok, held := l.handshakes.Allow(); ok {
		l.log.Warn("tls_handshake_failed", "error", message, "similar_failures_not_logged", held)
	}
	return len(line), nil
}

func probe(w http.ResponseWriter, status int, state string) {
	body, _ := json.Marshal(map[string]string{"status": state})
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

// Listen binds the ports (0 = any free port, for tests). It is separate
// from Run so a port already in use fails the start right away.
func (s *Server) Listen() error {
	var err error
	if s.publicLn, err = net.Listen("tcp", ":"+strconv.Itoa(s.cfg.WSPort)); err != nil {
		return fmt.Errorf("public port %d: %w", s.cfg.WSPort, err)
	}
	if s.opts.TLS != nil {
		config := s.opts.TLS.Clone()
		config.NextProtos = []string{"http/1.1"} // a WebSocket takes the whole connection over, which HTTP/2 has no word for
		s.publicLn = tls.NewListener(s.publicLn, config)
	}
	if s.adminLn, err = net.Listen("tcp", ":"+strconv.Itoa(s.cfg.AdminPort)); err != nil {
		_ = s.publicLn.Close()
		return fmt.Errorf("admin port %d: %w", s.cfg.AdminPort, err)
	}
	if s.opts.GRPC != nil {
		if s.grpcLn, err = net.Listen("tcp", ":"+strconv.Itoa(s.cfg.GRPCPort)); err != nil {
			_ = s.publicLn.Close()
			_ = s.adminLn.Close()
			return fmt.Errorf("gRPC port %d: %w", s.cfg.GRPCPort, err)
		}
	}
	return nil
}

// PublicAddr, AdminAddr and GRPCAddr are the bound addresses (after Listen).
func (s *Server) PublicAddr() string { return s.publicLn.Addr().String() }
func (s *Server) AdminAddr() string  { return s.adminLn.Addr().String() }
func (s *Server) GRPCAddr() string {
	if s.grpcLn == nil {
		return ""
	}
	return s.grpcLn.Addr().String()
}

// Run serves until ctx is cancelled (SIGTERM), then drains and stops. It
// returns early with an error if a server fails on its own.
func (s *Server) Run(ctx context.Context) error {
	errc := make(chan error, 3)
	go func() { errc <- serve(s.public, s.publicLn) }()
	go func() { errc <- serve(s.admin, s.adminLn) }()
	if s.opts.GRPC != nil {
		go func() { errc <- s.opts.GRPC.Serve(s.grpcLn) }()
	}
	s.ready.Store(true)
	s.log.Info("gateway_started", "ws_addr", s.PublicAddr(), "admin_addr", s.AdminAddr(), "grpc_addr", s.GRPCAddr())

	select {
	case err := <-errc:
		// A listener died (very rare). Stop and let Kubernetes restart the pod.
		s.ready.Store(false)
		_ = s.public.Close()
		_ = s.admin.Close()
		if s.opts.GRPC != nil {
			now, cancel := context.WithCancel(context.Background())
			cancel()
			_ = s.opts.GRPC.Shutdown(now)
		}
		return fmt.Errorf("server stopped unexpectedly: %w", err)
	case <-ctx.Done():
	}

	started := time.Now()
	s.ready.Store(false)
	s.log.Info("shutdown_started", "drain_delay_ms", s.cfg.DrainDelay.Milliseconds())
	time.Sleep(s.cfg.DrainDelay) // still serving: see the package comment

	stopCtx, cancel := context.WithTimeout(context.Background(), s.cfg.ShutdownTimeout)
	defer cancel()
	var hookErr error
	var hook sync.WaitGroup
	if s.opts.OnShutdown != nil {
		hook.Go(func() { hookErr = s.opts.OnShutdown(stopCtx) })
	}
	err := s.public.Shutdown(stopCtx)
	if err != nil {
		_ = s.public.Close()
	}
	hook.Wait()
	var grpcErr error
	if s.opts.GRPC != nil {
		grpcErr = s.opts.GRPC.Shutdown(stopCtx)
	}
	if err != nil || hookErr != nil || grpcErr != nil {
		err = ErrShutdownTimeout
		s.log.Warn("shutdown_timed_out", "shutdown_timeout_ms", s.cfg.ShutdownTimeout.Milliseconds())
	}
	// The admin port goes last: the liveness probe must keep passing while
	// the pod drains, or Kubernetes would kill it mid-drain.
	if s.admin.Shutdown(stopCtx) != nil {
		_ = s.admin.Close()
	}
	s.log.Info("shutdown_complete", "duration_ms", time.Since(started).Milliseconds())
	return err
}

func serve(srv *http.Server, ln net.Listener) error {
	if err := srv.Serve(ln); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}
