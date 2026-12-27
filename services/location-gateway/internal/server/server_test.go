package server

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/config"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func testConfig(drain, shutdown time.Duration) config.Config {
	return config.Config{ServiceName: "gw", PodName: "pod", WSPort: 0, AdminPort: 0,
		DrainDelay: drain, ShutdownTimeout: shutdown}
}

// start runs a server in the background and returns it, its logs and a
// function that sends "SIGTERM" and waits for Run's result.
func start(t *testing.T, cfg config.Config, opts Options) (*Server, *syncBuffer, func() error) {
	t.Helper()
	logs := &syncBuffer{}
	s := New(cfg, logging.New(logs, cfg.ServiceName, cfg.PodName, slog.LevelInfo), opts)
	if err := s.Listen(); err != nil {
		t.Fatal(err)
	}
	ctx, sigterm := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- s.Run(ctx) }()
	waitFor(t, "ready", func() bool { return status(s.AdminAddr(), "/readyz") == 200 })

	stopped := false
	stop := func() error {
		stopped = true
		sigterm()
		select {
		case err := <-done:
			return err
		case <-time.After(10 * time.Second):
			t.Fatal("Run did not return")
			return nil
		}
	}
	t.Cleanup(func() {
		if !stopped {
			_ = stop()
		}
	})
	return s, logs, stop
}

func status(addr, path string) int {
	resp, err := (&http.Client{Timeout: 2 * time.Second}).Get("http://" + addr + path)
	if err != nil {
		return 0
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); time.Sleep(10 * time.Millisecond) {
		if cond() {
			return
		}
	}
	t.Fatalf("timed out waiting for %s", what)
}

func TestPublicPortAnswersProblemJSONForUnknownPaths(t *testing.T) {
	s, _, _ := start(t, testConfig(0, time.Second), Options{})

	resp, err := http.Get("http://" + s.PublicAddr() + "/ws/nothing-here?token=x")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var body map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&body)
	if resp.StatusCode != 404 || resp.Header.Get("Content-Type") != "application/problem+json" ||
		body["code"] != "NOT_FOUND" || body["request_id"] != resp.Header.Get("X-Request-Id") {
		t.Fatalf("got %d %v %v", resp.StatusCode, resp.Header, body)
	}
	// Probes live on the admin port only: Envoy routes to the public one.
	if got := status(s.PublicAddr(), "/healthz"); got != 404 {
		t.Fatalf("public /healthz = %d", got)
	}
	if got := status(s.AdminAddr(), "/healthz"); got != 200 {
		t.Fatalf("admin /healthz = %d", got)
	}
}

func TestRoutesAreAddedToThePublicPort(t *testing.T) {
	s, _, _ := start(t, testConfig(0, time.Second), Options{Routes: func(mux *http.ServeMux) {
		mux.HandleFunc("GET /ws/ping", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) })
	}})
	if got := status(s.PublicAddr(), "/ws/ping"); got != 204 {
		t.Fatalf("route answered %d", got)
	}
}

// The SIGTERM sequence: not ready -> keep serving for the drain delay ->
// finish in-flight requests -> exit.
func TestSigtermDrainsBeforeStopping(t *testing.T) {
	arrived, release := make(chan struct{}), make(chan struct{})
	s, logs, stop := start(t, testConfig(400*time.Millisecond, 5*time.Second), Options{Routes: func(mux *http.ServeMux) {
		mux.HandleFunc("GET /slow", func(w http.ResponseWriter, _ *http.Request) {
			close(arrived)
			<-release
			_, _ = io.WriteString(w, "finished")
		})
	}})
	public, admin := s.PublicAddr(), s.AdminAddr()

	inFlight := make(chan string, 1)
	go func() {
		resp, err := http.Get("http://" + public + "/slow")
		if err != nil {
			inFlight <- "error: " + err.Error()
			return
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		inFlight <- strconv.Itoa(resp.StatusCode) + " " + string(b)
	}()
	select {
	case <-arrived:
	case <-time.After(5 * time.Second):
		t.Fatal("the slow request never arrived")
	}

	stopped := make(chan error, 1)
	began := time.Now()
	go func() { stopped <- stop() }()

	waitFor(t, "readiness to turn 503", func() bool { return status(admin, "/readyz") == 503 })
	if got := status(admin, "/healthz"); got != 200 {
		t.Fatalf("liveness must stay UP while draining, got %d", got)
	}
	if got := status(public, "/new-request"); got != 404 {
		t.Fatalf("new requests must still be served during the drain delay, got %d", got)
	}

	// After the drain delay the listener closes, but the request in flight
	// may finish, and the liveness probe must keep passing meanwhile.
	waitFor(t, "the public port to close", func() bool {
		conn, err := net.DialTimeout("tcp", public, 100*time.Millisecond)
		if err == nil {
			conn.Close()
		}
		return err != nil
	})
	if got := status(admin, "/healthz"); got != 200 {
		t.Fatalf("liveness must pass until in-flight requests are done, got %d", got)
	}

	close(release)
	if got := <-inFlight; got != "200 finished" {
		t.Fatalf("in-flight request: %s", got)
	}
	if err := <-stopped; err != nil {
		t.Fatalf("Run: %v", err)
	}
	if took := time.Since(began); took < 400*time.Millisecond {
		t.Fatalf("stopped after %s, before the 400 ms drain delay", took)
	}
	if _, err := net.DialTimeout("tcp", public, time.Second); err == nil {
		t.Fatal("public port still accepts connections after shutdown")
	}
	for _, event := range []string{"gateway_started", "shutdown_started", "shutdown_complete"} {
		if !strings.Contains(logs.String(), `"message":"`+event+`"`) {
			t.Errorf("missing log event %s", event)
		}
	}
}

func TestStuckRequestsAreCutOffAtTheShutdownTimeout(t *testing.T) {
	arrived, stuck := make(chan struct{}), make(chan struct{})
	t.Cleanup(func() { close(stuck) })
	s, logs, stop := start(t, testConfig(0, 300*time.Millisecond), Options{Routes: func(mux *http.ServeMux) {
		mux.HandleFunc("GET /stuck", func(w http.ResponseWriter, r *http.Request) {
			close(arrived)
			select {
			case <-stuck:
			case <-r.Context().Done(): // the connection was closed
			}
		})
	}})
	clientErr := make(chan error, 1)
	go func() {
		_, err := http.Get("http://" + s.PublicAddr() + "/stuck")
		clientErr <- err
	}()
	<-arrived

	began := time.Now()
	if err := stop(); !errors.Is(err, ErrShutdownTimeout) {
		t.Fatalf("Run returned %v, want ErrShutdownTimeout", err)
	}
	if took := time.Since(began); took > 2*time.Second {
		t.Fatalf("shutdown took %s with a 300 ms timeout", took)
	}
	select {
	case err := <-clientErr:
		if err == nil {
			t.Fatal("the stuck request should have been cut off")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("the stuck request is still open after the shutdown timeout")
	}
	if !strings.Contains(logs.String(), `"message":"shutdown_timed_out"`) {
		t.Fatal("shutdown_timed_out not logged")
	}
}

func TestABusyPortFailsTheStart(t *testing.T) {
	taken, err := net.Listen("tcp", ":0")
	if err != nil {
		t.Fatal(err)
	}
	defer taken.Close()
	cfg := testConfig(0, time.Second)
	cfg.AdminPort = taken.Addr().(*net.TCPAddr).Port

	s := New(cfg, logging.New(io.Discard, "gw", "pod", slog.LevelInfo), Options{})
	err = s.Listen()
	if err == nil || !strings.Contains(err.Error(), "admin port") {
		t.Fatalf("got %v", err)
	}
	// The public port it had already bound is released again.
	if s.publicLn != nil {
		if _, err := net.Listen("tcp", s.publicLn.Addr().String()); err != nil {
			t.Fatalf("public port not released: %v", err)
		}
	}
}

func TestServerLimits(t *testing.T) {
	s := New(testConfig(0, time.Second), logging.New(io.Discard, "gw", "pod", slog.LevelInfo), Options{})
	if s.public.ReadHeaderTimeout == 0 || s.public.ReadTimeout == 0 || s.public.WriteTimeout == 0 {
		t.Fatal("slow-client timeouts must be set")
	}
	if s.public.IdleTimeout <= 60*time.Second {
		t.Fatalf("IdleTimeout %s must outlast Envoy's 60 s upstream idle timeout", s.public.IdleTimeout)
	}
	if s.public.MaxHeaderBytes != 32<<10 || s.public.ErrorLog == nil {
		t.Fatal("header cap and JSON error log must be set")
	}
}

// When a whole city reconnects, thousands of handshakes are given up half-way.
func TestFailedHandshakesWriteOneLineAndNothingElseIsLost(t *testing.T) {
	logs := &syncBuffer{}
	s := New(testConfig(0, time.Second), logging.New(logs, "gw", "pod", slog.LevelInfo), Options{})
	for range 1000 {
		s.public.ErrorLog.Printf("http: TLS handshake error from 172.21.0.4:33698: EOF")
	}
	s.public.ErrorLog.Printf("http: Accept error: too many open files; retrying in 5ms")
	lines := strings.Split(strings.TrimSpace(logs.String()), "\n")
	if len(lines) != 2 || !strings.Contains(lines[0], `"tls_handshake_failed"`) || !strings.Contains(lines[1], "too many open files") {
		t.Fatalf("%d lines, want one handshake and one other error: %s", len(lines), lines[0])
	}
}

func TestReadinessAlsoWaitsForTheAppsCondition(t *testing.T) {
	var keysLoaded atomic.Bool
	logs := &syncBuffer{}
	s := New(testConfig(0, time.Second), logging.New(logs, "gw", "pod", slog.LevelInfo), Options{Ready: keysLoaded.Load})
	if err := s.Listen(); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- s.Run(ctx) }()
	defer func() { cancel(); <-done }()

	waitFor(t, "the admin port", func() bool { return status(s.AdminAddr(), "/healthz") == 200 })
	if got := status(s.AdminAddr(), "/readyz"); got != 503 {
		t.Fatalf("ready without signing keys: %d", got)
	}
	keysLoaded.Store(true)
	if got := status(s.AdminAddr(), "/readyz"); got != 200 {
		t.Fatalf("not ready with signing keys: %d", got)
	}
}

// Hijacked connections (WebSockets) are invisible to http.Server.Shutdown:
// the hook closes them, within the same deadline.
func TestOnShutdownRunsAfterTheDrainWithinTheTimeout(t *testing.T) {
	var calledAt atomic.Int64
	var hadDeadline atomic.Bool
	began := time.Now()
	_, _, stop := start(t, testConfig(200*time.Millisecond, time.Second), Options{
		OnShutdown: func(ctx context.Context) error {
			calledAt.Store(int64(time.Since(began)))
			_, ok := ctx.Deadline()
			hadDeadline.Store(ok)
			return nil
		},
	})
	began = time.Now()
	if err := stop(); err != nil {
		t.Fatal(err)
	}
	if at := time.Duration(calledAt.Load()); at < 200*time.Millisecond {
		t.Fatalf("hook ran %s after SIGTERM, before the 200 ms drain", at)
	}
	if !hadDeadline.Load() {
		t.Fatal("the hook must get the shutdown deadline")
	}

	_, _, stop = start(t, testConfig(0, 200*time.Millisecond), Options{
		OnShutdown: func(ctx context.Context) error { <-ctx.Done(); return ctx.Err() },
	})
	if err := stop(); !errors.Is(err, ErrShutdownTimeout) {
		t.Fatalf("a hook that runs out of time: %v", err)
	}
}

// fakeGRPC records when it was asked to stop.
type fakeGRPC struct {
	stopped chan struct{}
	onStop  func(ctx context.Context) error
	fail    error
}

func (f *fakeGRPC) Serve(ln net.Listener) error {
	defer ln.Close()
	if f.fail != nil {
		return f.fail
	}
	<-f.stopped
	return nil
}

func (f *fakeGRPC) Shutdown(ctx context.Context) error {
	defer close(f.stopped)
	if f.onStop != nil {
		return f.onStop(ctx)
	}
	return nil
}

// While the sockets close, core-platform must still hear "offline" for them.
// So gRPC stops after them, within the same time limit.
func TestGRPCStopsAfterTheSockets(t *testing.T) {
	var socketsClosed, early atomic.Bool
	g := &fakeGRPC{stopped: make(chan struct{}), onStop: func(ctx context.Context) error {
		if _, limited := ctx.Deadline(); !limited || !socketsClosed.Load() {
			early.Store(true)
		}
		return nil
	}}
	s, _, stop := start(t, testConfig(0, 2*time.Second), Options{GRPC: g, OnShutdown: func(context.Context) error {
		time.Sleep(200 * time.Millisecond)
		socketsClosed.Store(true)
		return nil
	}})
	if s.GRPCAddr() == "" {
		t.Fatal("no gRPC port")
	}
	if err := stop(); err != nil {
		t.Fatal(err)
	}
	if early.Load() {
		t.Fatal("gRPC stopped before the sockets, or without a time limit")
	}

	g = &fakeGRPC{stopped: make(chan struct{}), onStop: func(ctx context.Context) error { <-ctx.Done(); return ctx.Err() }}
	_, _, stop = start(t, testConfig(0, 200*time.Millisecond), Options{GRPC: g})
	if err := stop(); !errors.Is(err, ErrShutdownTimeout) {
		t.Fatalf("a call that runs out of time: %v", err)
	}
}

// A gateway without its gRPC port would look healthy and get no offers.
func TestAFailingGRPCServerStopsTheGateway(t *testing.T) {
	g := &fakeGRPC{stopped: make(chan struct{}), fail: errors.New("accept: too many open files")}
	s := New(testConfig(0, time.Second), logging.New(io.Discard, "gw", "pod", slog.LevelInfo), Options{GRPC: g})
	if err := s.Listen(); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- s.Run(context.Background()) }()
	select {
	case err := <-done:
		if err == nil || !strings.Contains(err.Error(), "too many open files") {
			t.Fatalf("got %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the gateway kept running")
	}

	taken, _ := net.Listen("tcp", ":0")
	defer taken.Close()
	cfg := testConfig(0, time.Second)
	cfg.GRPCPort = taken.Addr().(*net.TCPAddr).Port
	if err := New(cfg, logging.New(io.Discard, "gw", "pod", slog.LevelInfo), Options{GRPC: g}).Listen(); err == nil || !strings.Contains(err.Error(), "gRPC port") {
		t.Fatalf("a taken port: %v", err)
	}
}
