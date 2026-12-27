// Package socket serves the apps' WebSockets at /ws/connect.
//
// One socket = two goroutines: a reader (frames from the app) and a writer,
// the only code that ever writes to the connection (acks, pings, pongs,
// close frames, and what other services push: see push.go). Everything that
// wants to send puts the message on the socket's bounded queue, so writes
// never interleave and a slow phone can never block the code that sends to it.
//
// Rules on every socket:
//   - the access token comes from the Authorization header only (a token
//     in the URL is refused: URLs end up in logs);
//   - text (JSON) messages of at most 4 KB, also when split into fragments,
//     at most 8 fragments; anything else closes the socket with the
//     standard code (1002 protocol error, 1003 binary, 1007 bad UTF-8,
//     1009 too big);
//   - at most 5 frames at once, then 1 per second; a client that keeps
//     going over is disconnected (1008);
//   - the gateway pings every 15 s; 45 s without any frame from the app
//     means it is gone;
//   - the socket closes when the access token expires (4001): the app
//     reconnects with a fresh token, so a revoked user stays out;
//   - it closes at once when the user is logged out everywhere: a ban, a new
//     password (4003, see End);
//   - one socket per user: a newer one replaces the older (4002), and the
//     Registry records which pod holds it (Redis key ws:conn:{user id});
//   - when the pod stops, the apps move to other pods one after the other
//     (see Shutdown), each opening its new socket before the old one ends.
package socket

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gobwas/ws"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/httpx"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
)

const (
	// MaxMessageBytes is the largest message the gateway reads (a location
	// ping is ~120 bytes).
	MaxMessageBytes = 4096
	maxFragments    = 8
	sendQueueSize   = 16
	maxStrikes      = 10 // frames over the rate limit in a row before disconnecting
	maxLingerBytes  = 64 << 10

	notStoredLogEvery = 20 * time.Second // at most one location_not_stored line per pod

	// ShutdownReserve of the shutdown time is not used for moving apps to other
	// pods: the last ones need it for MoveOverlap and their close handshake.
	ShutdownReserve = 8 * time.Second

	// CodeTokenExpired closes a socket whose access token ran out.
	CodeTokenExpired ws.StatusCode = 4001
	// CodeReplaced closes a socket because the same account opened a newer
	// one. The app must not reconnect on it: two phones signed in to one
	// account would otherwise keep replacing each other.
	CodeReplaced ws.StatusCode = 4002
	// CodeLoginEnded closes the sockets of a user who was logged out everywhere.
	// The app shows the login screen: reconnecting with the same token ends the
	// same way.
	CodeLoginEnded ws.StatusCode = 4003
)

const loginEndedReason = "this login was ended; log in again"

// Verifier checks access tokens (auth.Verifier in production).
type Verifier interface {
	Verify(ctx context.Context, token string) (auth.Claims, error)
}

// Registry records which pod holds each user's socket (registry.Registry
// in production; nil records nothing, and nothing can be pushed).
type Registry interface {
	// Claim makes connID the user's socket; lost closes it when a newer
	// socket of the same user takes over, or the login was ended.
	Claim(userID, connID string, generation int64, lost func(registry.Loss))
	// Release forgets connID, leaving a newer socket's entry alone.
	Release(userID, connID string)
	// Local returns the user's current socket if it is on this pod.
	Local(userID string) (connID string, ok bool)
}

// Metrics counts what happens on the sockets (metrics.Metrics in
// production; nil counts nothing).
type Metrics interface {
	Handshake(result string) // "accepted" or the error code
	Message(result string)   // "ack" or the error code
	Closed(code string)      // the close code; "none" when the connection was lost
	RateLimited()
	BufferFull() // closed because the app did not read its messages
}

type noMetrics struct{}

func (noMetrics) Handshake(string) {}
func (noMetrics) Message(string)   {}
func (noMetrics) Closed(string)    {}
func (noMetrics) RateLimited()     {}
func (noMetrics) BufferFull()      {}

// Options configures a Hub. Zero durations and rates take the defaults.
type Options struct {
	Verifier       Verifier
	Log            *slog.Logger
	Sink           LocationSink // required
	Registry       Registry
	Metrics        Metrics
	MaxConnections int

	PingInterval time.Duration // 15 s: keeps Envoy's 65 s idle timeout and mobile NATs open
	PongWait     time.Duration // 45 s without any frame: the app is gone
	WriteTimeout time.Duration // 10 s for one frame to leave
	CloseGrace   time.Duration // 2 s for the app to answer our close frame
	RateBurst    int           // 5 frames at once ...
	RatePerSec   float64       // ... then 1 per second

	// ReconnectsPerSec is how many apps a stopping pod sends to the other
	// pods per second (0: all at once, without a warning).
	ReconnectsPerSec int
	// MoveOverlap (5 s) is how long an app's old socket stays after its turn,
	// so that the new one is open first: on a weak mobile network, or while
	// thousands connect, opening one can take seconds.
	MoveOverlap time.Duration
}

// Hub accepts sockets and keeps track of them.
type Hub struct {
	opt    Options
	log    *slog.Logger
	ctx    context.Context // for work done on behalf of sockets; ends after shutdown
	cancel context.CancelFunc

	notStored *logging.Throttle // failed location writes in the log

	active atomic.Int64 // sockets open or being opened (the cap counts both)

	mu      sync.Mutex
	conns   map[string]*conn // by connection ID
	closing bool
}

// NewHub returns a Hub ready to serve.
func NewHub(o Options) *Hub {
	def := func(d *time.Duration, v time.Duration) {
		if *d <= 0 {
			*d = v
		}
	}
	def(&o.PingInterval, 15*time.Second)
	def(&o.PongWait, 45*time.Second)
	def(&o.WriteTimeout, 10*time.Second)
	def(&o.CloseGrace, 2*time.Second)
	def(&o.MoveOverlap, 5*time.Second)
	if o.RateBurst <= 0 {
		o.RateBurst = 5
	}
	if o.RatePerSec <= 0 {
		o.RatePerSec = 1
	}
	if o.Metrics == nil {
		o.Metrics = noMetrics{}
	}
	ctx, cancel := context.WithCancel(context.Background())
	return &Hub{opt: o, log: o.Log, ctx: ctx, cancel: cancel, conns: make(map[string]*conn),
		notStored: logging.NewThrottle(notStoredLogEvery)}
}

// Count returns the sockets open or being opened on this pod.
func (h *Hub) Count() int64 { return h.active.Load() }

// ServeHTTP checks the handshake, then turns the request into a socket.
// Every refusal happens before the upgrade, as problem+json, so the app
// gets a reason it can act on.
func (h *Hub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	log := logging.With(r.Context(), h.log)
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		h.refuse(w, r, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "Open the socket with GET.")
		return
	}
	if q := r.URL.Query(); q.Has("token") || q.Has("access_token") {
		h.refuse(w, r, http.StatusBadRequest, "TOKEN_IN_URL",
			"Send the access token in the Authorization header, never in the URL.")
		return
	}
	if h.isClosing() {
		w.Header().Set("Retry-After", "1")
		h.refuse(w, r, http.StatusServiceUnavailable, "SHUTTING_DOWN", "This server is restarting; reconnect.")
		return
	}
	token, ok := bearer(r.Header.Get("Authorization"))
	if !ok {
		h.unauthenticated(w, r)
		return
	}
	claims, err := h.opt.Verifier.Verify(r.Context(), token)
	if errors.Is(err, auth.ErrNoKeys) { // nothing is wrong with the token: never a 401
		w.Header().Set("Retry-After", "1")
		h.refuse(w, r, http.StatusServiceUnavailable, "DEPENDENCY_UNAVAILABLE", "Logins cannot be checked right now; retry in a moment.")
		return
	}
	if err != nil {
		log.Info("ws_token_rejected", "error", err)
		h.unauthenticated(w, r)
		return
	}
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		w.Header().Set("Upgrade", "websocket")
		h.refuse(w, r, http.StatusUpgradeRequired, "WEBSOCKET_REQUIRED", "This endpoint only speaks WebSocket.")
		return
	}
	if h.active.Add(1) > int64(h.opt.MaxConnections) {
		h.active.Add(-1)
		log.Warn("ws_rejected_full", "max_connections", h.opt.MaxConnections)
		w.Header().Set("Retry-After", "1")
		h.refuse(w, r, http.StatusServiceUnavailable, "GATEWAY_FULL",
			"This server is full; retry and you will reach another one.")
		return
	}

	upgrader := ws.HTTPUpgrader{
		Timeout: h.opt.WriteTimeout,
		Header:  http.Header{httpx.RequestIDHeader: {logging.RequestID(r.Context())}},
	}
	raw, rw, _, err := upgrader.Upgrade(r, w) // also clears the HTTP server's read/write deadlines
	if err != nil {
		h.active.Add(-1)
		if raw != nil {
			_ = raw.Close() // gobwas wrote the error answer; the connection is ours to close
		}
		h.opt.Metrics.Handshake("HANDSHAKE_FAILED")
		log.Info("ws_handshake_failed", "error", err)
		return
	}
	h.opt.Metrics.Handshake("accepted")

	// net/http may already have read bytes the app sent right behind the
	// handshake (its first frame) into rw's buffer: keep them, then read the
	// connection itself. rw (8 KB of buffers) is dropped.
	src := io.Reader(raw)
	if n := rw.Reader.Buffered(); n > 0 {
		early := make([]byte, n)
		_, _ = io.ReadFull(rw.Reader, early)
		src = io.MultiReader(bytes.NewReader(early), raw)
	}

	id := newConnID()
	c := newConn(h, raw, bufio.NewReaderSize(src, 512), claims,
		log.With("conn_id", id, "user_id", claims.UserID, "role", claims.Role))
	c.id = id
	h.mu.Lock()
	h.conns[id] = c
	closing := h.closing
	h.mu.Unlock()
	// Before the loops start, so Release (when the socket ends) always comes
	// after Claim. A slow Redis delays the first frame by at most 500 ms.
	if h.opt.Registry != nil {
		h.opt.Registry.Claim(claims.UserID, c.id, claims.Generation, func(why registry.Loss) {
			if why == registry.LoginEnded {
				c.close(CodeLoginEnded, loginEndedReason)
				return
			}
			c.close(CodeReplaced, "replaced by a newer connection for this account")
		})
	}
	go c.writeLoop()
	go c.readLoop()
	if closing { // shutdown started while this handshake ran
		c.close(ws.StatusGoingAway, "server restarting; reconnect")
	}
}

// newConnID returns a random ID, unique across pods and restarts.
func newConnID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b) // never fails (crypto/rand)
	return hex.EncodeToString(b)
}

func (h *Hub) isClosing() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.closing
}

func (h *Hub) remove(c *conn) {
	h.mu.Lock()
	delete(h.conns, c.id)
	h.mu.Unlock()
	h.active.Add(-1)
}

// Shutdown refuses new sockets, moves the open ones to other pods and waits
// for them to end. Sockets still open when ctx ends are cut off.
//
// Closing all of them at once would make 20,000 apps reconnect in the same
// second: a token check and a Redis write each, on pods that are busy with
// their own. So the apps go one after the other, ReconnectsPerSec of them per
// second. Each gets its turn right away:
//
//	{"type":"reconnect","in_ms":7300}
//
// "In 7.3 s open a new socket; use this one until then." Nothing is missed:
// the old socket keeps working (positions, offers, the car on the rider's
// map) until the new one has taken its place in the Registry. An app that
// does not know the message gets 1001 (going away) MoveOverlap after its turn
// and reconnects then, spread out just the same.
func (h *Hub) Shutdown(ctx context.Context) error {
	h.mu.Lock()
	h.closing = true
	open := make([]*conn, 0, len(h.conns))
	for _, c := range h.conns {
		open = append(open, c)
	}
	h.mu.Unlock()
	defer h.cancel()

	gap := turnGap(ctx, len(open), h.opt.ReconnectsPerSec)
	h.log.Info("ws_shutdown_started", "open_sockets", len(open), "move_ms", (gap * time.Duration(len(open))).Milliseconds())
	for i, c := range open { // in the map's order, which is random
		c.moveIn(gap * time.Duration(i+1))
	}
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	for h.active.Load() > 0 {
		select {
		case <-ctx.Done():
			h.mu.Lock()
			left := len(h.conns)
			for _, c := range h.conns {
				_ = c.raw.Close()
			}
			h.mu.Unlock()
			h.log.Warn("ws_shutdown_cut_off", "open_sockets", left)
			return ctx.Err()
		case <-tick.C:
		}
	}
	h.log.Info("ws_shutdown_complete")
	return nil
}

// turnGap is the time between two apps' turns. It is shorter than asked for
// when that many sockets would not be gone before ctx ends: better a faster
// wave than sockets that are cut off without a word.
func turnGap(ctx context.Context, sockets, perSecond int) time.Duration {
	if perSecond <= 0 || sockets == 0 {
		return 0
	}
	gap := time.Second / time.Duration(perSecond)
	if deadline, ok := ctx.Deadline(); ok {
		gap = min(gap, max(0, time.Until(deadline)-ShutdownReserve)/time.Duration(sockets))
	}
	return gap
}

func bearer(header string) (string, bool) {
	const prefix = "Bearer "
	if len(header) <= len(prefix) || !strings.EqualFold(header[:len(prefix)], prefix) {
		return "", false
	}
	token := strings.TrimSpace(header[len(prefix):])
	return token, token != ""
}

// refuse answers a handshake with problem+json and counts it under its code.
func (h *Hub) refuse(w http.ResponseWriter, r *http.Request, status int, code, detail string) {
	h.opt.Metrics.Handshake(code)
	httpx.WriteProblem(w, r, status, code, detail)
}

func (h *Hub) unauthenticated(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
	h.refuse(w, r, http.StatusUnauthorized, "UNAUTHENTICATED",
		"A valid access token is required in the Authorization header.")
}
