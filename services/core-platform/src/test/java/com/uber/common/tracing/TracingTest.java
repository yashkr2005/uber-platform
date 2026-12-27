package com.uber.common.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TracingTest {

    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";
    private static final String SAVED = "00-" + TRACE + "-b7ad6b7169203331-01";

    private final List<SpanData> sent = new CopyOnWriteArrayList<>();
    private final Tracer tracer = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(new CleanSpans(new SpanExporter() {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            sent.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }))).build().get("test");
    private final Tracing tracing = new Tracing(tracer);

    @Test
    void aStepGoesOnWhereTheTraceWasWrittenDown() throws Exception {
        UUID trip = UUID.randomUUID();
        CompletableFuture<String> later = new CompletableFuture<>();
        String inside = tracing.step("trip COMPLETED", SAVED, trip, () -> {
            Tracing.note("result", "ok");
            Tracing.start("later", () -> later.complete(Tracing.here()));
            return Tracing.here();
        });
        assertThat(inside).startsWith("00-" + TRACE + "-").isNotEqualTo(SAVED);
        assertThat(later.get()).as("work that nobody waits for").isEqualTo(inside);
        assertThat(Tracing.here()).as("over").isNull();
        assertThat(sent).singleElement().satisfies(span -> {
            assertThat(span.getName()).isEqualTo("trip COMPLETED");
            assertThat(span.getTraceId()).isEqualTo(TRACE);
            assertThat(span.getParentSpanId()).isEqualTo("b7ad6b7169203331");
            assertThat(span.getAttributes().asMap()).containsOnly(
                    java.util.Map.entry(AttributeKey.stringKey("trip_id"), trip.toString()), java.util.Map.entry(AttributeKey.stringKey("result"), "ok"));
        });
    }

    @Test
    void theRequestThatCausedItIsLinkedAndAStepInAStepIsAPartOfIt() {
        Span request = tracer.spanBuilder("http post").startSpan();
        try (Scope ignored = request.makeCurrent()) {
            tracing.step("outer", SAVED, null, () -> tracing.step("inner", SAVED, null, () -> { }));
            Tracing.in(SAVED, () -> assertThat(Tracing.here()).isEqualTo(SAVED));
            assertThat(Tracing.here()).contains(request.getSpanContext().getTraceId());
        }
        SpanData inner = sent.get(0);
        SpanData outer = sent.get(1);
        assertThat(outer.getLinks()).singleElement().satisfies(link -> assertThat(link.getSpanContext()).isEqualTo(request.getSpanContext()));
        assertThat(inner.getParentSpanId()).isEqualTo(outer.getSpanId());
        assertThat(inner.getLinks()).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "x", "00-00000000000000000000000000000000-b7ad6b7169203331-01", "00-" + TRACE + "-0000000000000000-01",
            "00-" + TRACE + "-b7ad6b7169203331-01-more", "ff-" + TRACE + "-b7ad6b7169203331-01", "00-0AF7651916CD43DD8448EB211C80319C-b7ad6b7169203331-01"})
    void withoutATraceTheWorkIsDone(String nothing) {
        assertThat(tracing.<String>step("x", nothing, UUID.randomUUID(), () -> "done")).isEqualTo("done");
        boolean[] done = new boolean[1];
        Tracing.in(nothing, () -> done[0] = Tracing.here() == null);
        assertThat(done[0]).isTrue();
        assertThat(sent).isEmpty();
    }

    /** A library notes the whole exception. Its message stays here. */
    @Test
    void whatWentWrongIsSentWithoutItsWords() {
        assertThatThrownBy(() -> tracing.step("x", SAVED, null, () -> {
            Span.current().recordException(new IllegalStateException("+919876543210"));
            Span.current().setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "+919876543210");
            throw new IllegalArgumentException("Asha Rao");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(sent).singleElement().satisfies(span -> {
            assertThat(span.getEvents()).isEmpty();
            assertThat(span.getTotalRecordedEvents()).isZero();
            assertThat(span.getStatus().getStatusCode()).isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
            assertThat(span.getStatus().getDescription()).isEmpty();
            assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type"))).isEqualTo("IllegalArgumentException");
        });
        sent.clear();
        tracer.spanBuilder("http get /actuator/health").startSpan().end();
        assertThat(sent).as("a health check every few seconds").isEmpty();
    }

    @Test
    void onlyARequestBeginsATraceAndEveryPartFollowsIt() {
        Sampler sampler = new TracingConfig().sampler(1);
        assertThat(decision(sampler, null, SpanKind.SERVER)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
        for (SpanKind job : new SpanKind[]{SpanKind.INTERNAL, SpanKind.CONSUMER, SpanKind.CLIENT, SpanKind.PRODUCER}) {
            assertThat(decision(sampler, null, job)).as("a job that runs by itself: " + job).isEqualTo(SamplingDecision.DROP);
            assertThat(decision(sampler, "-01", job)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
        }
        assertThat(decision(sampler, "-00", SpanKind.SERVER)).as("Envoy has decided against it").isEqualTo(SamplingDecision.DROP);
        assertThat(decision(new TracingConfig().sampler(0), null, SpanKind.SERVER)).isEqualTo(SamplingDecision.DROP);
        assertThat(decision(new TracingConfig().sampler(0), "-01", SpanKind.SERVER)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
    }

    private static SamplingDecision decision(Sampler sampler, String parentFlags, SpanKind kind) {
        Context parent = parentFlags == null ? Context.root() : Context.root().with(Span.wrap(io.opentelemetry.api.trace.SpanContext.createFromRemoteParent(TRACE,
                "b7ad6b7169203331", io.opentelemetry.api.trace.TraceFlags.fromHex(parentFlags, 1), io.opentelemetry.api.trace.TraceState.getDefault())));
        return sampler.shouldSample(parent, TRACE, "x", kind, Attributes.empty(), List.of()).getDecision();
    }
}
