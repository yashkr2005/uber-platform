package com.uber.common.tracing;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * One ride is one trace, from the tap that books it to the payment.
 *
 * <p>A trace normally ends with its request. A ride goes on for an hour, on any pod: the
 * search for a driver, the driver's taps, an event in Kafka, the payment. So the booking
 * writes down where it is in the trace ({@code traceparent}, the W3C format), in
 * active_trips, in the headers of the events and with the payment, and whoever goes on
 * later continues there with {@link #step}.
 *
 * <p>A driver's tap has a trace of its own, begun by Envoy. The step it causes belongs to the
 * ride and has a link to that request.
 *
 * <p>What a span may say: names of steps, results, and the ID of the trip, to find it by.
 * Never names, numbers or places: Jaeger is open to more people than the database.
 */
@Component
public class Tracing {

    private static final Pattern TRACEPARENT = Pattern.compile("00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");

    private final Tracer tracer;

    public Tracing(Tracer tracer) {
        this.tracer = tracer;
    }

    /** To write down where we are; null when nobody records this. */
    public static String here() {
        return traceparent(Span.current().getSpanContext());
    }

    public static String traceparent(SpanContext span) {
        return span.isValid() && span.isSampled() ? "00-" + span.getTraceId() + "-" + span.getSpanId() + "-" + span.getTraceFlags().asHex() : null;
    }

    /** Says something about the step that is running. */
    public static void note(String key, Object value) {
        Span.current().setAttribute(key, String.valueOf(value));
    }

    /**
     * Does the work as a step of a trace that was written down.
     *
     * @param parent from {@link #here()}; null (nobody records it) or nonsense: only the work is done
     */
    public <T> T step(String name, String parent, UUID tripId, Supplier<T> work) {
        SpanContext saved = parse(parent);
        if (saved == null) {
            return work.get();
        }
        SpanContext now = Span.current().getSpanContext();
        // Called by another step of the same ride: then it is a part of that one.
        SpanBuilder builder = tracer.spanBuilder(name)
                .setParent(Context.current().with(now.getTraceId().equals(saved.getTraceId()) ? Span.current() : Span.wrap(saved)));
        if (now.isValid() && !now.getTraceId().equals(saved.getTraceId())) {
            builder.addLink(now);
        }
        if (tripId != null) {
            builder.setAttribute("trip_id", tripId.toString());
        }
        Span span = builder.startSpan();
        try (Scope ignored = span.makeCurrent()) {
            return work.get();
        } catch (RuntimeException | Error e) {
            // The kind of error only: its message can repeat what was sent.
            span.setStatus(StatusCode.ERROR).setAttribute("error.type", e.getClass().getSimpleName());
            throw e;
        } finally {
            span.end();
        }
    }

    public void step(String name, String parent, UUID tripId, Runnable work) {
        step(name, parent, tripId, () -> {
            work.run();
            return null;
        });
    }

    /** What this work starts belongs to the saved trace. The work itself is no step. */
    public static void in(String parent, Runnable work) {
        SpanContext saved = parse(parent);
        if (saved == null || Span.current().getSpanContext().getTraceId().equals(saved.getTraceId())) {
            work.run();
            return;
        }
        try (Scope ignored = Context.current().with(Span.wrap(saved)).makeCurrent()) {
            work.run();
        }
    }

    /** On a thread of its own, which nobody waits for, and still in the same trace. */
    public static void start(String thread, Runnable work) {
        Thread.ofVirtual().name(thread).start(Context.current().wrap(work));
    }

    private static SpanContext parse(String parent) {
        if (parent == null || !TRACEPARENT.matcher(parent).matches()) {
            return null;
        }
        return SpanContext.createFromRemoteParent(parent.substring(3, 35), parent.substring(36, 52), TraceFlags.fromHex(parent, 53), TraceState.getDefault());
    }
}
