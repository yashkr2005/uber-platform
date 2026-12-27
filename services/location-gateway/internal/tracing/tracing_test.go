package tracing

import (
	"bytes"
	"context"
	"log/slog"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"go.opentelemetry.io/otel/codes"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/trace"
	"google.golang.org/grpc/metadata"
)

const (
	traceID = "0af7651916cd43dd8448eb211c80319c"
	parent  = "00-" + traceID + "-b7ad6b7169203331-01"
)

type kept struct {
	mu    sync.Mutex
	spans []sdktrace.ReadOnlySpan
}

func (k *kept) ExportSpans(_ context.Context, spans []sdktrace.ReadOnlySpan) error {
	k.mu.Lock()
	defer k.mu.Unlock()
	k.spans = append(k.spans, spans...)
	return nil
}
func (k *kept) Shutdown(context.Context) error { return nil }

func incoming(headers ...string) context.Context {
	return metadata.NewIncomingContext(context.Background(), metadata.Pairs(headers...))
}

func TestACallIsAPartOfTheCallersTrace(t *testing.T) {
	var out kept
	tracer := To(&out, "location-gateway", "pod-1")
	ctx, done := tracer.Call(incoming("traceparent", parent), "PushRideOffer")
	if ID(ctx) != traceID {
		t.Errorf("trace in the call = %q", ID(ctx))
	}
	done("delivered", "trip-1", false)
	_, done = tracer.Call(incoming("traceparent", parent), "PushTripEvent")
	done("INTERNAL", "", true)
	if err := tracer.Close(context.Background()); err != nil {
		t.Fatal(err)
	}

	if len(out.spans) != 2 {
		t.Fatalf("%d spans", len(out.spans))
	}
	first, second := out.spans[0], out.spans[1]
	if first.Name() != "PushRideOffer" || first.SpanKind() != trace.SpanKindServer || first.Parent().SpanID().String() != "b7ad6b7169203331" ||
		first.SpanContext().TraceID().String() != traceID {
		t.Errorf("span = %v %v %v", first.Name(), first.SpanKind(), first.Parent())
	}
	if got := attributes(first); got != "result=delivered trip_id=trip-1" {
		t.Errorf("attributes = %q", got)
	}
	if got := attributes(second); got != "result=INTERNAL" || second.Status().Code != codes.Error || second.Status().Description != "" {
		t.Errorf("failed call: %q %v", got, second.Status())
	}
	if got := first.Resource().String(); got != "service.instance.id=pod-1,service.name=location-gateway" {
		t.Errorf("resource = %q", got)
	}
}

func attributes(s sdktrace.ReadOnlySpan) string {
	var list []string
	for _, a := range s.Attributes() {
		list = append(list, string(a.Key)+"="+a.Value.AsString())
	}
	return strings.Join(list, " ")
}

func TestWithoutARecordedTraceNothingIsWritten(t *testing.T) {
	var out kept
	tracer := To(&out, "location-gateway", "pod-1")
	for name, ctx := range map[string]context.Context{
		"no metadata":          context.Background(),
		"no header":            incoming("authorization", "Bearer x"),
		"not recorded":         incoming("traceparent", strings.TrimSuffix(parent, "1")+"0"),
		"nonsense":             incoming("traceparent", "00-x-y-01"),
		"two that contradict":  incoming("traceparent", parent, "traceparent", strings.Replace(parent, "0af", "1af", 1)),
		"a trace of only zero": incoming("traceparent", "00-"+strings.Repeat("0", 32)+"-b7ad6b7169203331-01"),
	} {
		ctx, done := tracer.Call(ctx, "PushRideOffer")
		done("delivered", "trip-1", false)
		if ID(ctx) != "" {
			t.Errorf("%s: %q", name, ID(ctx))
		}
	}
	if err := tracer.Close(context.Background()); err != nil || len(out.spans) != 0 {
		t.Errorf("%d spans, %v", len(out.spans), err)
	}
}

// Jaeger may be away for days. Nobody waits for it, and it fills no log.
func TestAJaegerThatDoesNotAnswerCostsNothing(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0") // accepts, and never says a word
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	var log lines
	tracer, err := New(ln.Addr().String(), "location-gateway", "pod-1", slog.New(slog.NewJSONHandler(&log, nil)))
	if err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	for range 5000 { // more than the queue holds
		_, done := tracer.Call(incoming("traceparent", parent), "PushRideOffer")
		done("delivered", "trip-1", false)
	}
	if took := time.Since(start); took > time.Second {
		t.Errorf("5000 calls took %s", took)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	start = time.Now()
	if err := tracer.Close(ctx); err == nil || time.Since(start) > 2*time.Second {
		t.Errorf("Close after %s: %v", time.Since(start), err)
	}
	if n := strings.Count(log.String(), "\n"); n > 1 {
		t.Errorf("%d log lines: %s", n, log.String())
	}
}

func TestOff(t *testing.T) {
	tracer, err := New("", "location-gateway", "pod-1", slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	ctx, done := tracer.Call(incoming("traceparent", parent), "PushRideOffer")
	done("delivered", "", false)
	if err := tracer.Close(ctx); err != nil {
		t.Error(err)
	}
}

type lines struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (l *lines) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.Write(p)
}
func (l *lines) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.String()
}
