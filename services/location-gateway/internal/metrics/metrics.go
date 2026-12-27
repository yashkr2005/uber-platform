// Package metrics holds the gateway's Prometheus metrics, served at /metrics
// on the admin port (8091), which Envoy never routes to.
//
// Labels only ever take values from a short fixed list. A user ID, a
// connection ID or anything else an app can choose would create a new time
// series per value and fill Prometheus' memory (and put personal data in it).
//
// Every counter exists at 0 from the start: Prometheus' rate() only sees an
// increase between two samples, so a counter born at 1 would hide the first
// failure.
package metrics

import (
	"net/http"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// Label values. "other" stands for anything not listed.
const other = "other"

var (
	handshakeResults = []string{"accepted", "METHOD_NOT_ALLOWED", "TOKEN_IN_URL", "SHUTTING_DOWN",
		"UNAUTHENTICATED", "DEPENDENCY_UNAVAILABLE", "WEBSOCKET_REQUIRED", "GATEWAY_FULL", "HANDSHAKE_FAILED"}
	messageResults = []string{"ack", "BAD_JSON", "UNKNOWN_TYPE", "FORBIDDEN", "INVALID_LOCATION", "IMPOSSIBLE_MOVE",
		"NOT_ONLINE", "UNAVAILABLE"}
	closeCodes   = []string{"none", "1000", "1001", "1002", "1003", "1007", "1008", "1009", "1011", "4001", "4002", "4003"}
	registryOps  = []string{"write", "renew", "delete"}
	kafkaResults = []string{"sent", "dropped", "failed"}
	liveResults  = []string{"same_pod", "other_pod", "rider_offline", "failed"}
	grpcMethods  = []string{"PushRideOffer", "PushTripEvent", "SyncTripTracking", "EndSession"}
	grpcResults  = []string{"DELIVERED", "OFFLINE", "BUFFER_FULL", "EXPIRED", "OK", "REFUSED", "UNAUTHENTICATED",
		"INVALID_ARGUMENT", "FAILED_PRECONDITION", "DEADLINE_EXCEEDED", "CANCELLED", "UNAVAILABLE", "INTERNAL"}
)

// Metrics is one gateway process's set of metrics.
type Metrics struct {
	reg        *prometheus.Registry
	handshakes *counter
	messages   *counter
	closes     *counter
	registry   *counter
	kafka      *counter
	live       *counter
	grpc       map[string]*counter // by method
	limited    prometheus.Counter
	bufferFull prometheus.Counter
	stores     prometheus.Histogram
}

// New returns the metrics, with Go's own (goroutines, memory, GC) and the
// process's (CPU, open files).
func New() *Metrics {
	reg := prometheus.NewRegistry()
	reg.MustRegister(collectors.NewGoCollector(), collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}))
	m := &Metrics{
		reg: reg,
		handshakes: newCounter(reg, "gateway_ws_handshakes_total",
			"Requests to open a WebSocket, by result (accepted, or the error code the app got).", "result", handshakeResults),
		messages: newCounter(reg, "gateway_ws_messages_total",
			"Messages from apps, by result (ack, or the error code the app got).", "result", messageResults),
		closes: newCounter(reg, "gateway_ws_closed_total",
			"Closed WebSockets by close code; none: the connection was lost.", "code", closeCodes),
		registry: newCounter(reg, "gateway_registry_errors_total",
			"Failed updates of the socket registry in Redis, by operation.", "operation", registryOps),
		kafka: newCounter(reg, "gateway_kafka_positions_total",
			"Driver positions for Kafka, by result (sent; dropped: the oldest, when the buffer was full; failed: refused by Kafka, or the pod stopped first).",
			"result", kafkaResults),
		live: newCounter(reg, "gateway_tracking_positions_total",
			"Positions of drivers on a trip, by how they reached the rider (same_pod, other_pod; rider_offline; failed: Redis did not answer or the rider's pod does not listen).",
			"result", liveResults),
		grpc: make(map[string]*counter, len(grpcMethods)),
		limited: prometheus.NewCounter(prometheus.CounterOpts{Name: "gateway_ws_frames_rate_limited_total",
			Help: "Frames dropped because the app sent more than its rate limit."}),
		bufferFull: prometheus.NewCounter(prometheus.CounterOpts{Name: "gateway_ws_buffer_full_total",
			Help: "WebSockets closed because the app stopped reading and its queue was full (also counted under close code 1008)."}),
		stores: prometheus.NewHistogram(prometheus.HistogramOpts{Name: "gateway_location_store_seconds",
			Help:    "Time to check and store one driver location in Redis, failed attempts included.",
			Buckets: []float64{.00025, .0005, .001, .0025, .005, .01, .025, .05, .1, .25, .5}}),
	}
	reg.MustRegister(m.limited, m.bufferFull, m.stores)
	for _, method := range grpcMethods {
		m.grpc[method] = newCounter(prometheus.WrapRegistererWith(prometheus.Labels{"method": method}, reg), "gateway_grpc_calls_total",
			"Calls from core-platform, by method and result (the delivery status, OK or REFUSED for tracking, or the gRPC error).",
			"result", grpcResults)
	}
	return m
}

// Handler serves the metrics in Prometheus' text format.
func (m *Metrics) Handler() http.Handler {
	return promhttp.HandlerFor(m.reg, promhttp.HandlerOpts{Registry: m.reg})
}

// Handshake counts one request to open a socket.
func (m *Metrics) Handshake(result string) { m.handshakes.inc(result) }

// Message counts one message from an app.
func (m *Metrics) Message(result string) { m.messages.inc(result) }

// Closed counts one closed socket; code is "none" when no close frame was sent.
func (m *Metrics) Closed(code string) { m.closes.inc(code) }

// RateLimited counts one dropped frame.
func (m *Metrics) RateLimited() { m.limited.Inc() }

// BufferFull counts one socket closed because its app stopped reading.
func (m *Metrics) BufferFull() { m.bufferFull.Inc() }

// LocationStored records how long storing one driver location took.
func (m *Metrics) LocationStored(took time.Duration) { m.stores.Observe(took.Seconds()) }

// KafkaPositions counts n positions under what became of them.
func (m *Metrics) KafkaPositions(result string, n int) { m.kafka.add(result, n) }

// Tracked counts n positions of drivers on a trip under how they reached the
// rider.
func (m *Metrics) Tracked(result string, n int) { m.live.add(result, n) }

// GRPCCall counts one call from core-platform. gRPC only passes on methods of
// the contract, so an unknown one is a method missing in the list above.
func (m *Metrics) GRPCCall(method, result string) {
	if c := m.grpc[method]; c != nil {
		c.inc(result)
	}
}

// RegistryError counts one failed Redis operation (write, renew, delete).
func (m *Metrics) RegistryError(operation string) { m.registry.inc(operation) }

// Gauge publishes a value that is read when Prometheus asks for it.
func (m *Metrics) Gauge(name, help string, read func() float64) {
	m.reg.MustRegister(prometheus.NewGaugeFunc(prometheus.GaugeOpts{Name: name, Help: help}, read))
}

// Counter publishes a number that only grows and is counted somewhere else.
func (m *Metrics) Counter(name, help string, read func() float64) {
	m.reg.MustRegister(prometheus.NewCounterFunc(prometheus.CounterOpts{Name: name, Help: help}, read))
}

// counter is a counter with one label whose values come from a fixed list.
type counter struct {
	vec   *prometheus.CounterVec
	known map[string]bool
}

func newCounter(reg prometheus.Registerer, name, help, label string, values []string) *counter {
	c := &counter{vec: prometheus.NewCounterVec(prometheus.CounterOpts{Name: name, Help: help}, []string{label}),
		known: make(map[string]bool, len(values))}
	reg.MustRegister(c.vec)
	for _, v := range values {
		c.known[v] = true
		c.vec.WithLabelValues(v)
	}
	c.vec.WithLabelValues(other)
	return c
}

func (c *counter) inc(value string) { c.add(value, 1) }

func (c *counter) add(value string, n int) {
	if !c.known[value] {
		value = other
	}
	c.vec.WithLabelValues(value).Add(float64(n))
}
