package socket

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/gobwas/ws"
	"github.com/redis/go-redis/v9"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/httpx"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging/logtest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
)

const (
	driverID = "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e"
	riderID  = "0193f4b2-7c1e-7d3a-9f00-000000000001"
)

// --- test harness ------------------------------------------------------------

type fakeVerifier map[string]auth.Claims

func (f fakeVerifier) Verify(_ context.Context, token string) (auth.Claims, error) {
	if token == "before-the-keys" {
		return auth.Claims{}, auth.ErrNoKeys
	}
	if c, ok := f[token]; ok {
		return c, nil
	}
	return auth.Claims{}, fmt.Errorf("%w: unknown test token", auth.ErrInvalidToken)
}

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

type recordingSink struct {
	mu   sync.Mutex
	locs []location.Ping
	fail func(location.Ping) error
}

func (s *recordingSink) Publish(_ context.Context, l location.Ping) error {
	if s.fail != nil {
		if err := s.fail(l); err != nil {
			return err
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.locs = append(s.locs, l)
	return nil
}

type env struct {
	hub  *Hub
	srv  *httptest.Server
	logs *syncBuffer
	sink *recordingSink
	url  string
}

func setup(t *testing.T, tune func(*Options)) *env {
	t.Helper()
	logs, sink := &syncBuffer{}, &recordingSink{}
	log := logging.New(logs, "location-gateway", "pod", slog.LevelDebug)
	expires := time.Now().Add(15 * time.Minute)
	o := Options{
		Verifier: fakeVerifier{
			"driver-token": {UserID: driverID, Role: "DRIVER", CityID: "BLR", ExpiresAt: expires},
			"rider-token":  {UserID: riderID, Role: "RIDER", CityID: "BLR", ExpiresAt: expires},
		},
		Log: log, Sink: sink, MaxConnections: 5000,
		PingInterval: time.Hour, PongWait: time.Hour, CloseGrace: 300 * time.Millisecond,
		RateBurst: 1000, RatePerSec: 1000, // most tests are not about the rate limit
	}
	if tune != nil {
		tune(&o)
	}
	hub := NewHub(o)
	mux := http.NewServeMux()
	mux.Handle("/ws/connect", hub)
	srv := httptest.NewServer(httpx.Middleware(log, mux))
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = hub.Shutdown(ctx)
		srv.Close()
	})
	return &env{hub: hub, srv: srv, logs: logs, sink: sink, url: "ws" + strings.TrimPrefix(srv.URL, "http") + "/ws/connect"}
}

type client struct {
	t    *testing.T
	conn net.Conn
	r    io.Reader
}

func (e *env) dial(t *testing.T, token string) *client {
	t.Helper()
	c, err := e.tryDial(token)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	c.t = t
	t.Cleanup(func() { c.conn.Close() })
	return c
}

func (e *env) tryDial(token string) (*client, error) {
	d := ws.Dialer{Timeout: 2 * time.Second,
		Header: ws.HandshakeHeaderHTTP(http.Header{"Authorization": {"Bearer " + token}})}
	conn, br, _, err := d.Dial(context.Background(), e.url)
	if err != nil {
		return nil, err
	}
	r := io.Reader(conn)
	if br != nil {
		r = io.MultiReader(br, conn)
	}
	return &client{conn: conn, r: r}, nil
}

func (c *client) frame(f ws.Frame) {
	c.t.Helper()
	if err := ws.WriteFrame(c.conn, ws.MaskFrame(f)); err != nil {
		c.t.Fatalf("write: %v", err)
	}
}

func (c *client) text(s string) { c.frame(ws.NewTextFrame([]byte(s))) }

// next returns the next frame from the gateway.
func (c *client) next() (ws.Frame, error) {
	_ = c.conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	return ws.ReadFrame(c.r)
}

// reply returns the next JSON message, skipping pings.
func (c *client) reply() map[string]any {
	c.t.Helper()
	for {
		f, err := c.next()
		if err != nil {
			c.t.Fatalf("waiting for a reply: %v", err)
		}
		switch f.Header.OpCode {
		case ws.OpPing:
			continue
		case ws.OpText:
			var m map[string]any
			if err := json.Unmarshal(f.Payload, &m); err != nil {
				c.t.Fatalf("reply is not JSON: %q", f.Payload)
			}
			return m
		default:
			code, reason := ws.ParseCloseFrameData(f.Payload)
			c.t.Fatalf("expected a reply, got %v (close %d %q)", f.Header.OpCode, code, reason)
		}
	}
}

// closed waits for the gateway's close frame and returns its code.
func (c *client) closed() ws.StatusCode {
	c.t.Helper()
	for {
		f, err := c.next()
		if err != nil {
			c.t.Fatalf("no close frame: %v", err)
		}
		if f.Header.OpCode == ws.OpClose {
			code, _ := ws.ParseCloseFrameData(f.Payload)
			return code
		}
	}
}

// gone reports whether the gateway closed the TCP connection within 3 s
// (frames still arriving, such as pings, do not extend the wait).
func (c *client) gone() bool {
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		_ = c.conn.SetReadDeadline(deadline)
		if _, err := ws.ReadFrame(c.r); err != nil {
			var ne net.Error
			return !(errors.As(err, &ne) && ne.Timeout())
		}
	}
	return false
}

func locationMsg(seq int, lat, lng float64) string {
	return fmt.Sprintf(`{"type":"location","seq":%d,"lat":%v,"lng":%v,"heading":90,"speed_mps":8.3,"accuracy_m":5}`, seq, lat, lng)
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); !cond(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
	}
}

// --- handshake ---------------------------------------------------------------

func TestTheHandshakeIsCheckedBeforeTheUpgrade(t *testing.T) {
	e := setup(t, nil)
	upgrade := map[string]string{"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
		"Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ=="}
	with := func(extra map[string]string) map[string]string {
		h := map[string]string{}
		for k, v := range upgrade {
			h[k] = v
		}
		for k, v := range extra {
			h[k] = v
		}
		return h
	}
	cases := []struct {
		name, method, query string
		header              map[string]string
		status              int
		code                string
	}{
		{"POST", "POST", "", with(map[string]string{"Authorization": "Bearer driver-token"}), 405, "METHOD_NOT_ALLOWED"},
		{"token in the URL", "GET", "?token=driver-token", with(map[string]string{"Authorization": "Bearer driver-token"}), 400, "TOKEN_IN_URL"},
		{"access_token in the URL", "GET", "?access_token=driver-token", upgrade, 400, "TOKEN_IN_URL"},
		{"no token", "GET", "", upgrade, 401, "UNAUTHENTICATED"},
		{"not a Bearer token", "GET", "", with(map[string]string{"Authorization": "Basic ZHJpdmVyOnB3"}), 401, "UNAUTHENTICATED"},
		{"bad token", "GET", "", with(map[string]string{"Authorization": "Bearer forged"}), 401, "UNAUTHENTICATED"},
		{"a token, but no keys to check it with", "GET", "", with(map[string]string{"Authorization": "Bearer before-the-keys"}), 503, "DEPENDENCY_UNAVAILABLE"},
		{"plain HTTP", "GET", "", map[string]string{"Authorization": "Bearer driver-token"}, 426, "WEBSOCKET_REQUIRED"},
	}
	for _, tc := range cases {
		req, _ := http.NewRequest(tc.method, e.srv.URL+"/ws/connect"+tc.query, nil)
		for k, v := range tc.header {
			req.Header.Set(k, v)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		if resp.StatusCode == http.StatusSwitchingProtocols { // the body is now the socket: never read it
			resp.Body.Close()
			t.Errorf("%s: upgraded (101), want %d %s", tc.name, tc.status, tc.code)
			continue
		}
		var body map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&body)
		resp.Body.Close()
		if resp.StatusCode != tc.status || body["code"] != tc.code ||
			resp.Header.Get("Content-Type") != "application/problem+json" {
			t.Errorf("%s: got %d %v", tc.name, resp.StatusCode, body)
		}
	}
	if strings.Contains(e.logs.String(), "driver-token") || strings.Contains(e.logs.String(), "forged") {
		t.Fatal("a token reached the logs")
	}
	if e.hub.Count() != 0 {
		t.Fatalf("refused handshakes hold %d slots", e.hub.Count())
	}
}

func TestADriverSendsALocationAndGetsAnAck(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	c.text(locationMsg(7, 12.9716, 77.5946))

	if r := c.reply(); r["type"] != "ack" || r["seq"] != float64(7) {
		t.Fatalf("reply %v", r)
	}
	e.sink.mu.Lock()
	got := e.sink.locs
	e.sink.mu.Unlock()
	if len(got) != 1 || got[0].DriverID != driverID || got[0].CityID != "BLR" || got[0].Lat != 12.9716 || got[0].Lng != 77.5946 ||
		*got[0].Heading != 90 {
		t.Fatalf("sink got %+v", got)
	}
	if !strings.Contains(e.logs.String(), `"http_status":101`) {
		t.Fatal("the handshake is not in the access log")
	}
	if strings.Contains(logtest.WithoutTimes(e.logs.String()), "12.9716") {
		t.Fatal("a driver's position reached the logs")
	}
}

// The phone felt something hard: the safety check in core-platform has to hear of it.
func TestAnImpactIsPassedOn(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	c.text(`{"type":"location","seq":1,"lat":12.9716,"lng":77.5946,"impact_g":6.2}`)
	if r := c.reply(); r["type"] != "ack" {
		t.Fatalf("reply %v", r)
	}
	e.sink.mu.Lock()
	defer e.sink.mu.Unlock()
	if len(e.sink.locs) != 1 || e.sink.locs[0].ImpactG == nil || *e.sink.locs[0].ImpactG != 6.2 {
		t.Fatalf("sink got %+v", e.sink.locs)
	}
}

func TestMessagesAreChecked(t *testing.T) {
	e := setup(t, nil)
	driver, rider := e.dial(t, "driver-token"), e.dial(t, "rider-token")

	rider.text(locationMsg(1, 12.97, 77.59))
	if r := rider.reply(); r["code"] != "FORBIDDEN" || r["seq"] != float64(1) {
		t.Fatalf("rider location: %v", r)
	}
	for _, tc := range []struct{ msg, code string }{
		{locationMsg(2, 91, 77.59), "INVALID_LOCATION"},
		{locationMsg(3, 12.97, -180.5), "INVALID_LOCATION"},
		{locationMsg(4, 0, 0), "INVALID_LOCATION"},
		{`{"type":"location","seq":5,"lat":12.97}`, "INVALID_LOCATION"},
		{`{"type":"location","seq":6,"lat":12.97,"lng":77.59,"speed_mps":400}`, "INVALID_LOCATION"},
		{`{"type":"location","seq":7,"lat":12.97,"lng":77.59,"heading":360}`, "INVALID_LOCATION"},
		{`{"type":"location","seq":9,"lat":12.97,"lng":77.59,"impact_g":-1}`, "INVALID_LOCATION"},
		{`{"type":"location","seq":9,"lat":12.97,"lng":77.59,"impact_g":1001}`, "INVALID_LOCATION"},
		{`not json`, "BAD_JSON"},
		{`[1,2]`, "BAD_JSON"},
		{`{"type":"teleport","seq":8}`, "UNKNOWN_TYPE"},
	} {
		driver.text(tc.msg)
		if r := driver.reply(); r["type"] != "error" || r["code"] != tc.code {
			t.Errorf("%s: got %v, want %s", tc.msg, r, tc.code)
		}
	}
	if len(e.sink.locs) != 0 {
		t.Fatalf("refused locations were stored: %v", e.sink.locs)
	}
}

// An impossible move is refused with its own code. The log names the driver
// and the distance, never the position, and at most once a minute per socket.
func TestAnImpossibleMoveIsRefusedAndLoggedOnce(t *testing.T) {
	e := setup(t, nil)
	e.sink.fail = func(l location.Ping) error {
		if l.Lat == 19.0761 {
			return location.ImpossibleMove{Metres: 845123, AllowedMetres: 722}
		}
		return nil
	}
	c := e.dial(t, "driver-token")
	for seq := 1; seq <= 3; seq++ {
		c.text(locationMsg(seq, 19.0761, 72.8778))
		if r := c.reply(); r["type"] != "error" || r["code"] != "IMPOSSIBLE_MOVE" || r["seq"] != float64(seq) {
			t.Fatalf("reply %v", r)
		}
	}
	c.text(locationMsg(4, 12.9716, 77.5946)) // the socket stays open
	if r := c.reply(); r["type"] != "ack" {
		t.Fatalf("reply %v", r)
	}
	logs := e.logs.String()
	if n := strings.Count(logs, "location_impossible_move"); n != 1 {
		t.Fatalf("%d log lines for 3 refused moves in a row, want 1", n)
	}
	if !strings.Contains(logs, `"moved_m":845123`) || !strings.Contains(logs, driverID) {
		t.Fatalf("the log does not say who moved how far: %s", logs)
	}
	if strings.Contains(logs, "19.0761") || strings.Contains(logs, "72.8778") {
		t.Fatal("a position reached the logs")
	}
}

func TestADriverWhoIsNotOnlineIsTold(t *testing.T) {
	e := setup(t, nil)
	e.sink.fail = func(location.Ping) error { return location.ErrNotOnline }
	c := e.dial(t, "driver-token")
	c.text(locationMsg(9, 12.97, 77.59))
	if r := c.reply(); r["type"] != "error" || r["code"] != "NOT_ONLINE" || r["seq"] != float64(9) {
		t.Fatalf("reply %v, want NOT_ONLINE for 9", r)
	}
	if strings.Contains(e.logs.String(), "location_not_stored") {
		t.Fatal("logged as a failure of Redis")
	}
}

// With Redis down every driver's ping fails: one log line per period for the
// whole pod, while each app still gets its answer.
func TestLocationsNotStoredAreLoggedOncePerPod(t *testing.T) {
	e := setup(t, nil)
	e.sink.fail = func(location.Ping) error { return errors.New("redis: connection refused") }
	for seq := 1; seq <= 20; seq++ {
		c := e.dial(t, "driver-token")
		c.text(locationMsg(seq, 12.9716, 77.5946))
		if r := c.reply(); r["code"] != "UNAVAILABLE" || r["seq"] != float64(seq) {
			t.Fatalf("reply %v", r)
		}
	}
	if n := strings.Count(e.logs.String(), "location_not_stored"); n != 1 {
		t.Fatalf("%d log lines for 20 drivers, want 1", n)
	}
}

// --- frames ----------------------------------------------------------------

func TestFragmentedMessagesAreReassembled(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	msg := []byte(locationMsg(9, 12.97, 77.59))
	third := len(msg) / 3

	c.frame(ws.NewFrame(ws.OpText, false, msg[:third]))
	c.frame(ws.NewPingFrame([]byte("mid")))                            // control frames may come between fragments
	c.frame(ws.NewFrame(ws.OpContinuation, false, msg[third:2*third])) // and must be answered
	c.frame(ws.NewFrame(ws.OpContinuation, true, msg[2*third:]))

	f, err := c.next()
	if err != nil || f.Header.OpCode != ws.OpPong || string(f.Payload) != "mid" {
		t.Fatalf("expected the pong first, got %v %q %v", f.Header.OpCode, f.Payload, err)
	}
	if r := c.reply(); r["type"] != "ack" || r["seq"] != float64(9) {
		t.Fatalf("reply %v", r)
	}
}

func TestOversizedAndWrongMessagesCloseTheSocket(t *testing.T) {
	e := setup(t, nil)
	big := []byte(`{"type":"location","pad":"` + strings.Repeat("x", 5000) + `"}`)
	cases := []struct {
		name   string
		frames []ws.Frame
		code   ws.StatusCode
	}{
		{"one 5 KB frame", []ws.Frame{ws.NewTextFrame(big)}, ws.StatusMessageTooBig},
		{"5 KB in small fragments", []ws.Frame{
			ws.NewFrame(ws.OpText, false, big[:3000]),
			ws.NewFrame(ws.OpContinuation, true, big[3000:])}, ws.StatusMessageTooBig},
		{"9 fragments", append([]ws.Frame{ws.NewFrame(ws.OpText, false, []byte("{"))},
			repeatFrame(ws.NewFrame(ws.OpContinuation, false, []byte(" ")), 9)...), ws.StatusPolicyViolation},
		{"binary", []ws.Frame{ws.NewBinaryFrame([]byte{1, 2, 3})}, ws.StatusUnsupportedData},
		{"invalid UTF-8", []ws.Frame{ws.NewTextFrame([]byte{'"', 0xff, 0xfe, '"'})}, ws.StatusInvalidFramePayloadData},
		{"continuation with no start", []ws.Frame{ws.NewFrame(ws.OpContinuation, true, []byte("x"))}, ws.StatusProtocolError},
		{"fragmented ping", []ws.Frame{ws.NewFrame(ws.OpPing, false, nil)}, ws.StatusProtocolError},
		{"126-byte ping", []ws.Frame{ws.NewPingFrame(make([]byte, 126))}, ws.StatusProtocolError},
		{"RSV1 set (no extension agreed)", []ws.Frame{withRsv(ws.NewTextFrame([]byte("{}")))}, ws.StatusProtocolError},
		{"close with code 999", []ws.Frame{ws.NewCloseFrame([]byte{0x03, 0xE7})}, ws.StatusProtocolError},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c := e.dial(t, "driver-token")
			for _, f := range tc.frames {
				c.frame(f)
			}
			if got := c.closed(); got != tc.code {
				t.Fatalf("close code %d, want %d", got, tc.code)
			}
		})
	}
}

func repeatFrame(f ws.Frame, n int) []ws.Frame {
	out := make([]ws.Frame, n)
	for i := range out {
		out[i] = f
	}
	return out
}

func withRsv(f ws.Frame) ws.Frame {
	f.Header.Rsv = ws.Rsv(true, false, false)
	return f
}

// Clients must mask their frames (RFC 6455 5.1).
func TestAnUnmaskedFrameIsAProtocolError(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	if err := ws.WriteFrame(c.conn, ws.NewTextFrame([]byte(locationMsg(1, 12.97, 77.59)))); err != nil {
		t.Fatal(err)
	}
	if got := c.closed(); got != ws.StatusProtocolError {
		t.Fatalf("close code %d", got)
	}
}

func TestTheAppsCloseIsEchoed(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	c.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusNormalClosure, "bye")))
	if got := c.closed(); got != ws.StatusNormalClosure {
		t.Fatalf("close code %d", got)
	}
	if !c.gone() {
		t.Fatal("TCP connection still open")
	}
	waitFor(t, "the slot to be freed", func() bool { return e.hub.Count() == 0 })
}

// When the gateway closes because of the app's own frame, the app may still
// be sending. Closing the connection over bytes nobody read makes the
// kernel reset it: the app's next write fails with "connection reset" and
// some phone network stacks drop the close frame with the code. The gateway
// must instead stop sending, drop what still arrives, and end cleanly.
func TestTheCloseIsOrderlyWhileTheAppKeepsSending(t *testing.T) {
	e := setup(t, nil)
	c := e.dial(t, "driver-token")
	c.frame(ws.NewBinaryFrame([]byte{1, 2, 3})) // refused: the gateway closes with 1003
	if got := c.closed(); got != ws.StatusUnsupportedData {
		t.Fatalf("close code %d", got)
	}
	for i := 0; i < 50; i++ { // the app had more on the way (frame() fails the test on a reset)
		c.text(locationMsg(i, 12.97, 77.59))
	}
	_ = c.conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := c.r.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("after the close frame: %v, want a clean end of stream (EOF)", err)
	}
}

// --- rate limit, heartbeat, expiry --------------------------------------------

func TestTheRateLimitWarnsThenDisconnects(t *testing.T) {
	e := setup(t, func(o *Options) { o.RateBurst, o.RatePerSec = 5, 1 })
	c := e.dial(t, "driver-token")
	for i := 1; i <= 6; i++ {
		c.text(locationMsg(i, 12.97, 77.59))
	}
	for i := 1; i <= 5; i++ {
		if r := c.reply(); r["type"] != "ack" {
			t.Fatalf("message %d within the burst: %v", i, r)
		}
	}
	if r := c.reply(); r["code"] != "RATE_LIMITED" {
		t.Fatalf("6th message: %v", r)
	}
	for i := 0; i < 20; i++ { // keeps flooding
		c.frame(ws.NewPingFrame(nil))
	}
	if got := c.closed(); got != ws.StatusPolicyViolation {
		t.Fatalf("close code %d", got)
	}
}

// Pings sent between the fragments of an unfinished message are frames too:
// they must not be a way around the rate limit.
func TestPingsBetweenFragmentsCountAgainstTheRateLimit(t *testing.T) {
	e := setup(t, func(o *Options) { o.RateBurst, o.RatePerSec = 5, 1 })
	c := e.dial(t, "driver-token")
	c.frame(ws.NewFrame(ws.OpText, false, []byte(`{"type":`))) // never finished
	for i := 0; i < 30; i++ {
		c.frame(ws.NewPingFrame(nil))
	}
	if got := c.closed(); got != ws.StatusPolicyViolation {
		t.Fatalf("close code %d, want 1008", got)
	}
}

func TestPingsKeepTheSocketAliveAndSilenceEndsIt(t *testing.T) {
	e := setup(t, func(o *Options) { o.PingInterval, o.PongWait = 30*time.Millisecond, 200*time.Millisecond })
	c := e.dial(t, "driver-token")

	// An app that answers pings stays connected well past PongWait.
	for until := time.Now().Add(600 * time.Millisecond); time.Now().Before(until); {
		f, err := c.next()
		if err != nil {
			t.Fatalf("socket ended while the app answered pings: %v", err)
		}
		if f.Header.OpCode == ws.OpPing {
			c.frame(ws.NewPongFrame(f.Payload))
		}
	}
	// One that goes silent is dropped after PongWait.
	started := time.Now()
	if !c.gone() {
		t.Fatal("silent socket not closed")
	}
	if took := time.Since(started); took > time.Second {
		t.Fatalf("silent socket closed after %s", took)
	}
}

func TestTheSocketClosesWhenTheTokenExpires(t *testing.T) {
	e := setup(t, func(o *Options) {
		o.Verifier = fakeVerifier{"short": {UserID: driverID, Role: "DRIVER", ExpiresAt: time.Now().Add(300 * time.Millisecond)}}
	})
	c := e.dial(t, "short")
	if got := c.closed(); got != CodeTokenExpired {
		t.Fatalf("close code %d, want 4001", got)
	}
}

// --- capacity and shutdown ------------------------------------------------------

func TestTheConnectionCapRefusesWith503(t *testing.T) {
	e := setup(t, func(o *Options) { o.MaxConnections = 2 })
	first := e.dial(t, "driver-token")
	e.dial(t, "rider-token")

	req, _ := http.NewRequest("GET", e.srv.URL+"/ws/connect", nil)
	for k, v := range map[string]string{"Authorization": "Bearer driver-token", "Connection": "Upgrade",
		"Upgrade": "websocket", "Sec-WebSocket-Version": "13", "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ=="} {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 503 || resp.Header.Get("Retry-After") == "" {
		t.Fatalf("third socket: %d", resp.StatusCode)
	}

	first.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusNormalClosure, "")))
	waitFor(t, "a free slot", func() bool { return e.hub.Count() == 1 })
	if _, err := e.tryDial("driver-token"); err != nil {
		t.Fatalf("a freed slot must be usable: %v", err)
	}
}

func TestShutdownSaysGoingAwayAndRefusesNewSockets(t *testing.T) {
	e := setup(t, nil)
	clients := []*client{e.dial(t, "driver-token"), e.dial(t, "rider-token"), e.dial(t, "driver-token")}

	done := make(chan error, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		done <- e.hub.Shutdown(ctx)
	}()
	for _, c := range clients {
		if got := c.closed(); got != ws.StatusGoingAway {
			t.Fatalf("close code %d, want 1001", got)
		}
		c.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusGoingAway, "")))
	}
	if err := <-done; err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	if _, err := e.tryDial("driver-token"); err == nil {
		t.Fatal("a new socket was accepted during shutdown")
	}
}

// Every app gets its own turn, and its old socket works until then.
func TestAStoppingPodMovesTheAppsOneAfterTheOther(t *testing.T) {
	const apps, perSecond, overlap = 40, 100, 200 * time.Millisecond
	e := setup(t, func(o *Options) { o.ReconnectsPerSec, o.MoveOverlap = perSecond, overlap })
	clients := make([]*client, apps)
	for i := range clients {
		clients[i] = e.dial(t, "driver-token")
	}
	// dial returns with the answer to the handshake, a moment before the pod
	// knows the socket. One that is not known yet has nothing to lose: it is
	// closed with 1001 at once, without a turn.
	waitFor(t, "all sockets to be known", func() bool {
		e.hub.mu.Lock()
		defer e.hub.mu.Unlock()
		return len(e.hub.conns) == apps
	})
	started, done := time.Now(), make(chan error, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		done <- e.hub.Shutdown(ctx)
	}()

	var mu sync.Mutex
	turns := map[float64]bool{}
	var wg sync.WaitGroup
	for _, c := range clients {
		wg.Go(func() {
			m := c.reply()
			if m["type"] != "reconnect" {
				t.Errorf("first message %v, want reconnect", m)
				return
			}
			in := m["in_ms"].(float64)
			mu.Lock()
			turns[in] = true
			mu.Unlock()
			c.text(locationMsg(7, 12.97, 77.59)) // the old socket still works
			if r := c.reply(); r["type"] != "ack" {
				t.Errorf("answer %v before the turn, want an ack", r)
			}
			if code := c.closed(); code != ws.StatusGoingAway {
				t.Errorf("close code %d, want 1001", code)
			}
			if at := time.Since(started); at < time.Duration(in)*time.Millisecond+overlap {
				t.Errorf("closed after %s, before its turn (%v ms) and the overlap", at, in)
			}
			c.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusGoingAway, "")))
		})
	}
	wg.Wait()
	if err := <-done; err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	for i := 1; i <= apps; i++ {
		if !turns[float64(i*1000/perSecond)] {
			t.Fatalf("nobody's turn is at %d ms: %v", i*1000/perSecond, turns)
		}
	}
	if len(e.sink.locs) != apps {
		t.Fatalf("%d of %d positions sent during the shutdown were stored", len(e.sink.locs), apps)
	}
}

// Little time left: the wave gets faster, but nobody is cut off without a word.
func TestTheTurnsFitIntoTheShutdownTime(t *testing.T) {
	for _, c := range []struct {
		left               time.Duration
		sockets, perSecond int
		want               time.Duration
	}{
		{30 * time.Second, 20_000, 1000, time.Millisecond}, // 20 s for everybody
		{ShutdownReserve + 5*time.Second, 20_000, 1000, 250 * time.Microsecond},
		{ShutdownReserve - time.Second, 20_000, 1000, 0},
		{30 * time.Second, 5, 1000, time.Millisecond}, // few apps: over at once
		{30 * time.Second, 0, 1000, 0},
		{30 * time.Second, 20_000, 0, 0},
	} {
		ctx, cancel := context.WithTimeout(context.Background(), c.left)
		got := turnGap(ctx, c.sockets, c.perSecond)
		cancel()
		if got > c.want || got < c.want-c.want/100 {
			t.Errorf("%d sockets, %s left: %s between two turns, want %s", c.sockets, c.left, got, c.want)
		}
	}
}

func TestShutdownCutsOffSocketsThatNeverAnswer(t *testing.T) {
	e := setup(t, func(o *Options) { o.CloseGrace = time.Minute })
	c := e.dial(t, "driver-token")

	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	started := time.Now()
	if err := e.hub.Shutdown(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("Shutdown returned %v", err)
	}
	if took := time.Since(started); took > time.Second {
		t.Fatalf("Shutdown took %s", took)
	}
	if !c.gone() {
		t.Fatal("the silent socket is still open")
	}
}

// --- the review findings ------------------------------------------------------

// A frame sent right behind the handshake lands in net/http's read buffer.
// It must not be lost when the connection is taken over.
func TestAFrameSentWithTheHandshakeIsNotLost(t *testing.T) {
	e := setup(t, nil)
	conn, err := net.Dial("tcp", strings.TrimPrefix(e.srv.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	var buf bytes.Buffer
	buf.WriteString("GET /ws/connect HTTP/1.1\r\nHost: gw\r\nAuthorization: Bearer driver-token\r\n" +
		"Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
		"Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
	_ = ws.WriteFrame(&buf, ws.MaskFrame(ws.NewTextFrame([]byte(locationMsg(42, 12.97, 77.59)))))
	if _, err := conn.Write(buf.Bytes()); err != nil { // one write: handshake + first frame
		t.Fatal(err)
	}
	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, nil)
	if err != nil || resp.StatusCode != 101 || resp.Header.Get("X-Request-Id") == "" {
		t.Fatalf("handshake: %v %v", resp, err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	f, err := ws.ReadFrame(br)
	if err != nil || !strings.Contains(string(f.Payload), `"seq":42`) {
		t.Fatalf("the early frame was lost: %q %v", f.Payload, err)
	}
}

// Acks, pongs and pings come from different goroutines; one writer keeps
// every frame whole (run with -race).
//
// The app keeps at most 8 messages unanswered: with the test's rate limit
// of 1000 it could otherwise outrun the writer and fill the 16-reply queue
// (BUFFER_FULL), which production's burst of 5 cannot do.
func TestFramesFromManySourcesNeverInterleave(t *testing.T) {
	e := setup(t, func(o *Options) { o.PingInterval = time.Millisecond })
	c := e.dial(t, "driver-token")
	const n = 200
	window := make(chan struct{}, 8)
	var app sync.WaitGroup
	app.Go(func() {
		for i := 1; i <= n; i++ {
			window <- struct{}{}
			c.frame(ws.NewTextFrame([]byte(locationMsg(i, 12.97, 77.59))))
			c.frame(ws.NewPingFrame([]byte(fmt.Sprintf("p%d", i))))
		}
	})
	acks := 0
	for acks < n {
		f, err := c.next()
		if err != nil {
			t.Fatalf("after %d acks: %v", acks, err)
		}
		switch f.Header.OpCode {
		case ws.OpText:
			var r map[string]any
			if err := json.Unmarshal(f.Payload, &r); err != nil || r["type"] != "ack" {
				t.Fatalf("damaged frame: %q", f.Payload)
			}
			acks++
			<-window
		case ws.OpPing, ws.OpPong:
		default:
			t.Fatalf("unexpected %v %q", f.Header.OpCode, f.Payload)
		}
	}
	app.Wait() // its last ping comes after the last ack: only then may the test hang up
}

// The HTTP server's read/write timeouts (10 s in production) must not end
// a socket that lives for hours.
func TestASocketOutlivesTheHTTPServerTimeouts(t *testing.T) {
	e := setup(t, nil)
	srv := &http.Server{Handler: e.srv.Config.Handler, ReadTimeout: 200 * time.Millisecond,
		WriteTimeout: 200 * time.Millisecond, ReadHeaderTimeout: 200 * time.Millisecond}
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	go func() { _ = srv.Serve(ln) }()
	defer srv.Close()
	e.url = "ws://" + ln.Addr().String() + "/ws/connect"

	c := e.dial(t, "driver-token")
	time.Sleep(600 * time.Millisecond)
	c.text(locationMsg(1, 12.97, 77.59))
	if r := c.reply(); r["type"] != "ack" {
		t.Fatalf("reply %v", r)
	}
}

func TestASlowReaderIsDisconnectedNotWaitedFor(t *testing.T) {
	h := NewHub(Options{Verifier: fakeVerifier{}, Log: logging.New(io.Discard, "gw", "pod", slog.LevelInfo)})
	server, peer := net.Pipe()
	defer peer.Close()
	c := newConn(h, server, server, auth.Claims{ExpiresAt: time.Now().Add(time.Hour)}, h.log)
	for i := 0; i < sendQueueSize; i++ {
		if !c.send([]byte("{}")) {
			t.Fatalf("queue refused message %d of %d", i+1, sendQueueSize)
		}
	}
	accepted := make(chan bool, 1)
	go func() { accepted <- c.send([]byte("{}")) }()
	select {
	case ok := <-accepted:
		if ok {
			t.Fatal("a full queue must refuse")
		}
	case <-time.After(time.Second):
		t.Fatal("send waited on a full queue: a slow phone would block the code sending to it")
	}
	select {
	case <-c.stop:
		if c.closeCode != ws.StatusPolicyViolation || !strings.HasPrefix(c.closeReason, "BUFFER_FULL") {
			t.Fatalf("close %d %q, want 1008 BUFFER_FULL", c.closeCode, c.closeReason)
		}
	default:
		t.Fatal("a full queue must close the socket")
	}
}

// A phone that stops reading (lost signal, frozen app) fills the TCP buffers
// and blocks the writer mid-frame. The write deadline frees the socket;
// without it the writer, and the socket, would hang forever.
//
// ws_closed is written before the socket leaves the count (the log writer
// here is slow on purpose): Shutdown, which waits for the count, returns
// only after every socket's line.
func TestAPhoneThatStopsReadingIsDroppedAfterTheWriteTimeout(t *testing.T) {
	logs := &syncBuffer{}
	h := NewHub(Options{Verifier: fakeVerifier{}, WriteTimeout: 100 * time.Millisecond,
		Log: logging.New(slowWriter{logs}, "gw", "pod", slog.LevelInfo)})
	server, peer := net.Pipe() // a write blocks until the peer reads, and the peer never does
	defer peer.Close()
	c := newConn(h, server, server, auth.Claims{ExpiresAt: time.Now().Add(time.Hour)}, h.log)
	h.active.Add(1)
	go c.writeLoop()

	c.send([]byte(`{"type":"ack","seq":1}`))
	waitFor(t, "the stuck socket to be released", func() bool { return h.Count() == 0 })
	if !strings.Contains(logs.String(), `"ws_close_reason":"write failed`) {
		t.Fatalf("ws_closed does not say why: %s", logs.String())
	}
}

func TestAPanicClosesOnlyThatSocket(t *testing.T) {
	e := setup(t, nil)
	e.sink.fail = func(l location.Ping) error {
		if l.Lat == 66.6 {
			panic("bug in the location pipeline")
		}
		return nil
	}
	victim, bystander := e.dial(t, "driver-token"), e.dial(t, "driver-token")
	victim.text(locationMsg(1, 66.6, 77.59))
	if got := victim.closed(); got != ws.StatusInternalServerError {
		t.Fatalf("close code %d", got)
	}
	bystander.text(locationMsg(2, 12.97, 77.59))
	if r := bystander.reply(); r["type"] != "ack" {
		t.Fatalf("the other socket: %v", r)
	}
	if !strings.Contains(e.logs.String(), `"message":"ws_reader_panicked"`) {
		t.Fatal("panic not logged")
	}
}

// Goroutine per socket, measured: what does an idle socket cost?
func TestMemoryPerIdleSocket(t *testing.T) {
	if testing.Short() {
		t.Skip("opens 2000 sockets")
	}
	e := setup(t, nil)
	addr := strings.TrimPrefix(e.srv.URL, "http://")
	const n = 2000

	runtime.GC()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	goroutines := runtime.NumGoroutine()

	conns := make([]net.Conn, 0, n)
	defer func() {
		for _, c := range conns {
			c.Close()
		}
	}()
	handshake := []byte("GET /ws/connect HTTP/1.1\r\nHost: gw\r\nAuthorization: Bearer driver-token\r\n" +
		"Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
		"Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
	reply := make([]byte, 512)
	for i := 0; i < n; i++ {
		c, err := net.Dial("tcp", addr)
		if err != nil {
			t.Fatalf("socket %d: %v", i, err)
		}
		conns = append(conns, c)
		_, _ = c.Write(handshake)
		if k, err := c.Read(reply); err != nil || !bytes.HasPrefix(reply[:k], []byte("HTTP/1.1 101")) {
			t.Fatalf("socket %d: %q %v", i, reply[:k], err)
		}
	}
	waitFor(t, "all sockets", func() bool { return e.hub.Count() == n })
	time.Sleep(200 * time.Millisecond) // let every goroutine park

	runtime.GC()
	runtime.ReadMemStats(&after)
	perSocket := float64(after.HeapInuse+after.StackInuse-before.HeapInuse-before.StackInuse) / n
	perGoroutines := float64(runtime.NumGoroutine()-goroutines) / n
	t.Logf("idle socket: %.1f KB (server side plus the test's client end), %.1f goroutines", perSocket/1024, perGoroutines)
	if perSocket > 40*1024 {
		t.Fatalf("%.1f KB per idle socket", perSocket/1024)
	}
	if perGoroutines > 2.05 {
		t.Fatalf("%.2f goroutines per socket, want 2 (reader + writer)", perGoroutines)
	}
}

// --- the socket registry (Day 12) ---------------------------------------------

// withRegistry gives the hub a real Registry on an in-memory Redis.
func withRegistry(t *testing.T, o *Options) *redis.Client {
	t.Helper()
	mini := miniredis.RunT(t)
	rdb := registry.NewClient(identity.Redis{Addr: mini.Addr()})
	t.Cleanup(func() { rdb.Close() })
	o.Registry = registry.New(rdb, registry.Options{Pod: "10.0.4.18:9090", Log: o.Log})
	return rdb
}

func entry(rdb *redis.Client, userID string) string {
	v, _ := rdb.Get(context.Background(), registry.Key(userID)).Result()
	return v
}

// acked waits for an ack: the socket's loops start only after Claim, so
// its entry is in Redis by then (the 101 alone does not promise that).
func acked(t *testing.T, c *client) {
	t.Helper()
	c.text(locationMsg(1, 12.97, 77.59))
	if r := c.reply(); r["type"] != "ack" {
		t.Fatalf("reply %v", r)
	}
}

func TestTheRegistryNamesTheSocketUntilItCloses(t *testing.T) {
	var rdb *redis.Client
	e := setup(t, func(o *Options) { rdb = withRegistry(t, o) })
	c := e.dial(t, "driver-token")
	acked(t, c)
	got := strings.Fields(entry(rdb, driverID))
	if len(got) != 3 || got[0] != "10.0.4.18:9090" || len(got[1]) != 16 {
		t.Fatalf("entry %q, want the pod address, a 16-hex-digit connection ID and the claim time", got)
	}
	c.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusNormalClosure, "")))
	c.closed()
	waitFor(t, "the entry to be deleted", func() bool { return entry(rdb, driverID) == "" })
	// ws_closed is written as the socket ends; its conn_id is the one Redis held.
	waitFor(t, "ws_closed", func() bool { return strings.Contains(e.logs.String(), `"message":"ws_closed"`) })
	if !strings.Contains(e.logs.String(), `"conn_id":"`+got[1]+`"`) {
		t.Fatal("the connection ID in Redis must match the one in the logs")
	}
}

// One socket per account: a newer one (the phone switched from Wi-Fi to
// mobile data, or a second phone) closes the older one with 4002.
func TestANewerSocketForTheSameAccountReplacesTheOlder(t *testing.T) {
	var rdb *redis.Client
	e := setup(t, func(o *Options) { rdb = withRegistry(t, o) })
	older := e.dial(t, "driver-token")
	acked(t, older)
	first := entry(rdb, driverID)
	newer := e.dial(t, "driver-token")

	if got := older.closed(); got != CodeReplaced {
		t.Fatalf("older socket: close code %d, want 4002", got)
	}
	acked(t, newer)
	waitFor(t, "the older socket to end", func() bool { return e.hub.Count() == 1 })
	if got := entry(rdb, driverID); got == first || got == "" {
		t.Fatalf("entry %q must name the newer socket (older was %q)", got, first)
	}
}

// "Log out everywhere", a ban, a new password: core-platform calls End. A socket
// that was opened with a newer token stays, however late the call arrives.
func TestALoginThatWasEndedClosesTheSocket(t *testing.T) {
	var rdb *redis.Client
	e := setup(t, func(o *Options) {
		rdb = withRegistry(t, o)
		o.Verifier = fakeVerifier{"old": {UserID: driverID, Role: "DRIVER", CityID: "BLR", Generation: 3, ExpiresAt: time.Now().Add(time.Hour)},
			"new": {UserID: driverID, Role: "DRIVER", CityID: "BLR", Generation: 4, ExpiresAt: time.Now().Add(time.Hour)}}
	})
	if err := e.hub.End(driverID, 4); !errors.Is(err, ErrOffline) {
		t.Fatalf("nobody connected: %v", err)
	}
	phone := e.dial(t, "old")
	acked(t, phone)
	if err := e.hub.End(driverID, 3); !errors.Is(err, ErrOffline) {
		t.Fatalf("a call that is older than the socket: %v", err)
	}
	if err := e.hub.End(driverID, 4); err != nil {
		t.Fatal(err)
	}
	if got := phone.closed(); got != CodeLoginEnded {
		t.Fatalf("close code %d, want 4003", got)
	}
	waitFor(t, "the entry to go", func() bool { return entry(rdb, driverID) == "" })

	// The app that reconnects with the same token learns the same reason.
	rdb.Set(context.Background(), "auth:gen:{"+driverID+"}", 4, time.Minute)
	if got := e.dial(t, "old").closed(); got != CodeLoginEnded {
		t.Fatalf("reconnected with the old token: close code %d, want 4003", got)
	}
	again := e.dial(t, "new")
	acked(t, again)
	waitFor(t, "the old sockets to end", func() bool { return e.hub.Count() == 1 })
	if err := e.hub.End(driverID, 4); !errors.Is(err, ErrOffline) {
		t.Fatalf("the new login's socket must stay: %v", err)
	}
	again.text(`{"type":"nonsense"}`)
	if r := again.reply(); r["type"] != "error" {
		t.Fatalf("the new login's socket does not answer: %v", r)
	}
}

// slowRelease makes each Release take a while, so the test can tell
// whether Shutdown waits for them.
type slowRelease struct{ Registry }

func (s slowRelease) Release(userID, connID string) {
	time.Sleep(100 * time.Millisecond)
	s.Registry.Release(userID, connID)
}

// A stopping pod must have deleted its entries when Shutdown returns, or
// dispatch would keep pushing offers to a pod that is gone.
func TestShutdownDeletesEveryEntryBeforeReturning(t *testing.T) {
	var rdb *redis.Client
	const otherDriver = "0193f4b2-7c1e-7d3a-9f00-000000000002"
	e := setup(t, func(o *Options) {
		rdb = withRegistry(t, o)
		o.Registry = slowRelease{o.Registry}
		expires := time.Now().Add(time.Hour)
		o.Verifier = fakeVerifier{
			"driver-token": {UserID: driverID, Role: "DRIVER", ExpiresAt: expires},
			"rider-token":  {UserID: riderID, Role: "RIDER", ExpiresAt: expires},
			"other-driver": {UserID: otherDriver, Role: "DRIVER", ExpiresAt: expires},
		}
	})
	for _, token := range []string{"driver-token", "rider-token", "other-driver"} {
		c := e.dial(t, token)
		c.text(locationMsg(1, 12.97, 77.59)) // any reply (the rider's is FORBIDDEN) means Claim ran
		c.reply()
	}
	for _, id := range []string{driverID, riderID, otherDriver} {
		if entry(rdb, id) == "" {
			t.Fatalf("no entry for %s before Shutdown", id)
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := e.hub.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{driverID, riderID, otherDriver} {
		if got := entry(rdb, id); got != "" {
			t.Fatalf("entry of %s still there after Shutdown: %q", id, got)
		}
	}
}

// A Redis that accepts connections and never answers (overloaded, or a
// half-dead network path) must not keep drivers offline: the socket works,
// its first answer is late by at most the 500 ms call limit.
func TestASilentRedisDelaysTheFirstAckByAtMostHalfASecond(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var held sync.WaitGroup
	conns := make(chan net.Conn, 16)
	held.Add(1)
	go func() {
		defer held.Done()
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			conns <- c // read nothing, answer nothing
		}
	}()
	t.Cleanup(func() {
		ln.Close()
		held.Wait()
		close(conns)
		for c := range conns {
			c.Close()
		}
	})
	e := setup(t, func(o *Options) {
		rdb := registry.NewClient(identity.Redis{Addr: ln.Addr().String()})
		t.Cleanup(func() { rdb.Close() })
		o.Registry = registry.New(rdb, registry.Options{Pod: "10.0.4.18:9090", Log: o.Log})
	})

	start := time.Now()
	c := e.dial(t, "driver-token")
	acked(t, c)
	if took := time.Since(start); took > 900*time.Millisecond {
		t.Fatalf("first ack after %v with a silent Redis, want about 500 ms at most", took)
	}
	if !strings.Contains(e.logs.String(), `"message":"ws_registry_write_failed"`) {
		t.Fatalf("the failed write was not logged: %s", e.logs.String())
	}
}

// slowWriter takes 100 ms to write a ws_closed line.
type slowWriter struct{ w io.Writer }

func (s slowWriter) Write(p []byte) (int, error) {
	if bytes.Contains(p, []byte(`"ws_closed"`)) {
		time.Sleep(100 * time.Millisecond)
	}
	return s.w.Write(p)
}

// slowClaim makes Claim take a while, as on a slow Redis.
type slowClaim struct{ Registry }

func (s slowClaim) Claim(userID, connID string, generation int64, lost func(registry.Loss)) {
	time.Sleep(100 * time.Millisecond)
	s.Registry.Claim(userID, connID, generation, lost)
}

// A socket that ends at once (the app closes right after the handshake)
// must leave no entry: Claim runs before the socket's loops start, so its
// Release can only come after it.
func TestAnInstantlyClosedSocketLeavesNoEntry(t *testing.T) {
	var rdb *redis.Client
	e := setup(t, func(o *Options) {
		rdb = withRegistry(t, o)
		o.Registry = slowClaim{o.Registry}
	})
	c := e.dial(t, "driver-token")
	c.frame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusNormalClosure, "")))
	c.closed()
	waitFor(t, "the socket to end", func() bool { return e.hub.Count() == 0 })
	time.Sleep(200 * time.Millisecond) // a Claim running late would have written by now
	if got := entry(rdb, driverID); got != "" {
		t.Fatalf("a closed socket left an entry: %q", got)
	}
}
