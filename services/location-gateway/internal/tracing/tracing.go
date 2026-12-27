// Package tracing puts the gateway's part of a ride into the ride's trace: the
// offer on the driver's screen, the updates, live tracking. core-platform sends
// the ID of the trace with each call (the W3C header traceparent); the spans go
// to Jaeger.
//
// The gateway never begins a trace itself. A driver sends a position every few
// seconds for a whole shift, and no trace of that would help anybody.
package tracing

import (
	"context"
	"fmt"
	"log/slog"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/trace"
	"go.opentelemetry.io/otel/trace/noop"
	"google.golang.org/grpc/metadata"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

const failureLogEvery = time.Minute

// Tracer writes the spans of gRPC calls.
type Tracer struct {
	tracer trace.Tracer
	flush  func(context.Context) error
	stop   func(context.Context) error
}

// New returns a Tracer that sends to addr (host:port, OTLP over gRPC), in the
// background: a call never waits for it, and while nobody answers there, spans
// are thrown away. Without addr it does nothing.
func New(addr, service, pod string, log *slog.Logger) (*Tracer, error) {
	if addr == "" {
		return Off(), nil
	}
	// Not encrypted, like core-platform's: inside the cluster's network.
	exporter, err := otlptracegrpc.New(context.Background(), otlptracegrpc.WithEndpoint(addr), otlptracegrpc.WithInsecure(),
		otlptracegrpc.WithTimeout(5*time.Second))
	if err != nil {
		return nil, fmt.Errorf("traces: %w", err)
	}
	failures := logging.NewThrottle(failureLogEvery)
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) { // else plain text on stderr
		if ok, held := failures.Allow(); ok {
			log.Warn("traces_not_sent", "error", err, "similar_errors_not_logged", held)
		}
	}))
	return To(exporter, service, pod), nil
}

// Off returns a Tracer that does nothing.
func Off() *Tracer {
	nothing := func(context.Context) error { return nil }
	return &Tracer{tracer: noop.NewTracerProvider().Tracer(""), flush: nothing, stop: nothing}
}

// To returns a Tracer that sends to exporter.
func To(exporter sdktrace.SpanExporter, service, pod string) *Tracer {
	provider := sdktrace.NewTracerProvider(sdktrace.WithBatcher(exporter),
		// Only what core-platform records, and nothing by itself.
		sdktrace.WithSampler(sdktrace.ParentBased(sdktrace.NeverSample())),
		sdktrace.WithResource(resource.NewSchemaless(attribute.String("service.name", service), attribute.String("service.instance.id", pod))))
	return &Tracer{tracer: provider.Tracer("location-gateway"), flush: provider.ForceFlush, stop: provider.Shutdown}
}

// ForceFlush sends what is in memory, without waiting for the next round.
func (t *Tracer) ForceFlush(ctx context.Context) error { return t.flush(ctx) }

// Close sends what is still in memory, until ctx ends.
func (t *Tracer) Close(ctx context.Context) error { return t.stop(ctx) }

// Call begins the span of a gRPC call, in the trace its caller has named. Call
// done with the result when it is over.
func (t *Tracer) Call(ctx context.Context, method string) (_ context.Context, done func(result, tripID string, failed bool)) {
	md, _ := metadata.FromIncomingContext(ctx)
	ctx = propagation.TraceContext{}.Extract(ctx, header(md))
	ctx, span := t.tracer.Start(ctx, method, trace.WithSpanKind(trace.SpanKindServer))
	return ctx, func(result, tripID string, failed bool) {
		span.SetAttributes(attribute.String("result", result))
		if tripID != "" {
			span.SetAttributes(attribute.String("trip_id", tripID))
		}
		if failed {
			span.SetStatus(codes.Error, "") // no text: it can repeat what was sent
		}
		span.End()
	}
}

// ID is the ID of the trace ctx belongs to, for the log; "" if nobody records it.
func ID(ctx context.Context) string {
	if sc := trace.SpanContextFromContext(ctx); sc.IsSampled() {
		return sc.TraceID().String()
	}
	return ""
}

// header lets propagation read gRPC's metadata.
type header metadata.MD

func (h header) Get(key string) string {
	if v := metadata.MD(h).Get(key); len(v) == 1 {
		return v[0]
	}
	return "" // none, or two that contradict each other
}
func (header) Set(string, string) {}
func (header) Keys() []string     { return nil }
