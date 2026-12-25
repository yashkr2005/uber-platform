package socket

import (
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gobwas/ws"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/metrics"
)

func scrape(m *metrics.Metrics) string {
	rec := httptest.NewRecorder()
	m.Handler().ServeHTTP(rec, httptest.NewRequest("GET", "/metrics", nil))
	return rec.Body.String()
}

// waitMetrics waits until /metrics has every line (counters move just after
// the app sees the effect).
func waitMetrics(t *testing.T, m *metrics.Metrics, lines ...string) {
	t.Helper()
	for deadline := time.Now().Add(3 * time.Second); ; time.Sleep(10 * time.Millisecond) {
		body, missing := scrape(m), ""
		for _, line := range lines {
			if !strings.Contains(body, "\n"+line+"\n") {
				missing = line
			}
		}
		if missing == "" {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("no line %q in:\n%s", missing, body)
		}
	}
}

func TestEveryOutcomeIsCountedUnderItsOwnName(t *testing.T) {
	m := metrics.New()
	sink := &recordingSink{fail: func(l location.Ping) error { // 1,1 cannot be stored, 2,2 is a teleport
		switch l.Lat {
		case 1:
			return io.ErrClosedPipe
		case 2:
			return location.ImpossibleMove{Metres: 900, AllowedMetres: 700}
		}
		return nil
	}}
	e := setup(t, func(o *Options) {
		o.Metrics, o.Sink, o.MaxConnections, o.RateBurst, o.RatePerSec = m, sink, 2, 7, 0.001
	})

	get := func(method, query string, header http.Header) {
		req, _ := http.NewRequest(method, "http"+strings.TrimPrefix(e.url, "ws")+query, nil)
		req.Header = header
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
	}
	auth := http.Header{"Authorization": {"Bearer driver-token"}}
	get("POST", "", auth)
	get("GET", "?token=x", auth)
	get("GET", "", http.Header{})
	get("GET", "", http.Header{"Authorization": {"Bearer forged"}})
	get("GET", "", auth)                                                                            // no upgrade
	get("GET", "", http.Header{"Authorization": {"Bearer driver-token"}, "Upgrade": {"websocket"}}) // broken handshake

	driver, rider := e.dial(t, "driver-token"), e.dial(t, "rider-token")
	if c, err := e.tryDial("driver-token"); err == nil {
		c.conn.Close()
		t.Fatal("over the cap")
	}
	say := func(c *client, text string) {
		_ = ws.WriteFrame(c.conn, ws.MaskFrame(ws.NewTextFrame([]byte(text))))
	}
	say(rider, `{"type":"location","lat":12.9,"lng":77.5}`)
	say(driver, `{"type":"location","lat":12.9,"lng":77.5}`)
	say(driver, `{"type":"location","lat":99,"lng":77.5}`)
	say(driver, `{"type":"dance"}`)
	say(driver, `not json`)
	say(driver, `{"type":"location","lat":1,"lng":1}`)
	say(driver, `{"type":"location","lat":2,"lng":2}`)
	say(driver, `{"type":"dance"}`)
	say(driver, `{}`) // the 8th and 9th frame: over the limit
	say(driver, `{}`)
	waitMetrics(t, m, `gateway_ws_frames_rate_limited_total 2`)

	_ = ws.WriteFrame(rider.conn, ws.MaskFrame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusNormalClosure, ""))))
	_ = ws.WriteFrame(driver.conn, ws.MaskFrame(ws.NewBinaryFrame([]byte{1})))

	waitMetrics(t, m,
		`gateway_ws_handshakes_total{result="METHOD_NOT_ALLOWED"} 1`,
		`gateway_ws_handshakes_total{result="TOKEN_IN_URL"} 1`,
		`gateway_ws_handshakes_total{result="UNAUTHENTICATED"} 2`,
		`gateway_ws_handshakes_total{result="WEBSOCKET_REQUIRED"} 1`,
		`gateway_ws_handshakes_total{result="HANDSHAKE_FAILED"} 1`,
		`gateway_ws_handshakes_total{result="GATEWAY_FULL"} 1`,
		`gateway_ws_handshakes_total{result="accepted"} 2`,
		`gateway_ws_messages_total{result="ack"} 1`,
		`gateway_ws_messages_total{result="FORBIDDEN"} 1`,
		`gateway_ws_messages_total{result="INVALID_LOCATION"} 1`,
		`gateway_ws_messages_total{result="IMPOSSIBLE_MOVE"} 1`,
		`gateway_ws_messages_total{result="UNKNOWN_TYPE"} 2`,
		`gateway_ws_messages_total{result="BAD_JSON"} 1`,
		`gateway_ws_messages_total{result="UNAVAILABLE"} 1`,
		`gateway_ws_closed_total{code="1000"} 1`,
		`gateway_ws_closed_total{code="1003"} 1`,
		`gateway_ws_buffer_full_total 0`,
		// Nothing the gateway does itself may end up as "other".
		`gateway_ws_handshakes_total{result="other"} 0`,
		`gateway_ws_messages_total{result="other"} 0`,
		`gateway_ws_closed_total{code="other"} 0`)
}

// A phone on a bad network and an app that floods the gateway both get 1008;
// only the first may count as BUFFER_FULL.
func TestASlowPhoneIsToldApartFromAMisbehavingApp(t *testing.T) {
	m := metrics.New()
	h := NewHub(Options{Verifier: fakeVerifier{}, Metrics: m, WriteTimeout: 50 * time.Millisecond,
		Log: logging.New(io.Discard, "gw", "pod", slog.LevelInfo)})
	open := func() *conn {
		server, peer := net.Pipe() // a write blocks: this peer never reads
		t.Cleanup(func() { peer.Close() })
		h.active.Add(1)
		return newConn(h, server, server, auth.Claims{ExpiresAt: time.Now().Add(time.Hour)}, h.log)
	}

	slow := open()
	for slow.send([]byte("{}")) { // until the queue is full
	}
	slow.send([]byte("{}")) // still full: the same socket is not counted again
	go slow.writeLoop()

	flooding := open()
	flooding.close(closeFor(errRateLimited))
	go flooding.writeLoop()

	waitMetrics(t, m, `gateway_ws_closed_total{code="1008"} 2`, `gateway_ws_buffer_full_total 1`)
}
