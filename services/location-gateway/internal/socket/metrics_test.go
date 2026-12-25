package socket

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gobwas/ws"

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
	sink := &recordingSink{fail: func(l Location) error { // storing 1,1 fails
		if l.Lat == 1 {
			return io.ErrClosedPipe
		}
		return nil
	}}
	e := setup(t, func(o *Options) {
		o.Metrics, o.Sink, o.MaxConnections, o.RateBurst, o.RatePerSec = m, sink, 2, 6, 0.001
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
	say(driver, `{"type":"dance"}`)
	say(driver, `{}`) // the 7th and 8th frame: over the limit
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
		`gateway_ws_messages_total{result="UNKNOWN_TYPE"} 2`,
		`gateway_ws_messages_total{result="BAD_JSON"} 1`,
		`gateway_ws_messages_total{result="UNAVAILABLE"} 1`,
		`gateway_ws_closed_total{code="1000"} 1`,
		`gateway_ws_closed_total{code="1003"} 1`,
		// Nothing the gateway does itself may end up as "other".
		`gateway_ws_handshakes_total{result="other"} 0`,
		`gateway_ws_messages_total{result="other"} 0`,
		`gateway_ws_closed_total{code="other"} 0`)
}
