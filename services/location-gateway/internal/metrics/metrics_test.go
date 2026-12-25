package metrics

import (
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"
)

func scrape(t *testing.T, m *Metrics) string {
	t.Helper()
	rec := httptest.NewRecorder()
	m.Handler().ServeHTTP(rec, httptest.NewRequest("GET", "/metrics", nil))
	if rec.Code != 200 {
		t.Fatalf("status %d", rec.Code)
	}
	return rec.Body.String()
}

func has(t *testing.T, body, line string) {
	t.Helper()
	if !strings.Contains("\n"+body, "\n"+line+"\n") {
		t.Errorf("no line %q", line)
	}
}

// An alert on rate() misses a counter that first appears at 1.
func TestCountersExistAtZeroBeforeAnythingHappens(t *testing.T) {
	body := scrape(t, New())
	for _, line := range []string{
		`gateway_ws_handshakes_total{result="GATEWAY_FULL"} 0`,
		`gateway_ws_messages_total{result="ack"} 0`,
		`gateway_ws_closed_total{code="4002"} 0`,
		`gateway_registry_errors_total{operation="renew"} 0`,
		`gateway_ws_frames_rate_limited_total 0`,
		`gateway_ws_buffer_full_total 0`,
	} {
		has(t, body, line)
	}
	if !strings.Contains(body, "go_goroutines ") {
		t.Error("Go runtime metrics missing")
	}
}

// An app picks its own close code (1000-4999): a hostile one must not be able
// to create thousands of time series.
func TestValuesAnAppChoosesCannotCreateNewSeries(t *testing.T) {
	m := New()
	before := strings.Count(scrape(t, m), "gateway_ws_closed_total{")
	for code := 3000; code < 4000; code++ {
		m.Closed(fmt.Sprint(code))
	}
	body := scrape(t, m)
	if after := strings.Count(body, "gateway_ws_closed_total{"); after != before {
		t.Fatalf("%d series became %d", before, after)
	}
	has(t, body, `gateway_ws_closed_total{code="other"} 1000`)
}

func TestAGaugeIsReadAtScrapeTime(t *testing.T) {
	m, v := New(), 1.0
	m.Gauge("gateway_test", "test", func() float64 { return v })
	has(t, scrape(t, m), "gateway_test 1")
	v = 7
	has(t, scrape(t, m), "gateway_test 7")
}
