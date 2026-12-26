package metrics

import (
	"fmt"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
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
		`gateway_ws_closed_total{code="4003"} 0`,
		`gateway_registry_errors_total{operation="renew"} 0`,
		`gateway_ws_frames_rate_limited_total 0`,
		`gateway_ws_buffer_full_total 0`,
		`gateway_tracking_positions_total{result="failed"} 0`,
		`gateway_grpc_calls_total{method="PushRideOffer",result="UNAUTHENTICATED"} 0`,
		`gateway_grpc_calls_total{method="SyncTripTracking",result="UNAVAILABLE"} 0`,
		`gateway_grpc_calls_total{method="EndSession",result="DELIVERED"} 0`,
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

func TestCallsAreCountedByMethodAndResult(t *testing.T) {
	m := New()
	m.GRPCCall("PushTripEvent", "OFFLINE")
	m.GRPCCall("PushTripEvent", "Aborted") // not in the list
	m.GRPCCall("Unknown", "OK")            // must not crash
	body := scrape(t, m)
	has(t, body, `gateway_grpc_calls_total{method="PushTripEvent",result="OFFLINE"} 1`)
	has(t, body, `gateway_grpc_calls_total{method="PushTripEvent",result="other"} 1`)
	has(t, body, `gateway_grpc_calls_total{method="PushRideOffer",result="OFFLINE"} 0`)
}

// The lists here must name everything the contract and its server can report,
// or an alert on a result would silently look at "other".
func TestEveryDeliveryStatusAndMethodHasItsOwnSeries(t *testing.T) {
	service := dispatchv1.File_dispatch_v1_dispatch_proto.Services().ByName("LocationGatewayService").Methods()
	for i := range service.Len() {
		if name := string(service.Get(i).Name()); !slices.Contains(grpcMethods, name) {
			t.Errorf("method %s is not counted", name)
		}
	}
	for n, name := range dispatchv1.DeliveryStatus_name {
		if short := strings.TrimPrefix(name, "DELIVERY_STATUS_"); n != 0 && !slices.Contains(grpcResults, short) {
			t.Errorf("status %s is not counted", short)
		}
	}
}
