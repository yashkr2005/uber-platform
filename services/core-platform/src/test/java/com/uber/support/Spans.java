package com.uber.support;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestComponent;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Stands in for Jaeger: keeps what leaves the program. */
@TestComponent
public class Spans implements SpanExporter {

    private final List<SpanData> all = new CopyOnWriteArrayList<>();
    private final ObjectProvider<SdkTracerProvider> provider;

    public Spans(ObjectProvider<SdkTracerProvider> provider) {
        this.provider = provider;
    }

    /** Those of one trace; all: of every trace. */
    public List<SpanData> of(String traceId) {
        return all().stream().filter(span -> span.getTraceId().equals(traceId)).toList();
    }

    public List<SpanData> all() {
        provider.getObject().forceFlush().join(5, TimeUnit.SECONDS);
        return List.copyOf(all);
    }

    /** As Envoy sends it. */
    public static String traceparent(String traceId, boolean recorded) {
        return "00-" + traceId + "-" + hex() + (recorded ? "-01" : "-00");
    }

    public static String newTrace() {
        return hex() + hex();
    }

    private static String hex() {
        return "%016x".formatted(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE));
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        all.addAll(spans);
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
}
