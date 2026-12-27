package com.uber.common.tracing;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SpanExporters;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.observation.SecurityObservationSettings;

import java.util.List;

/** What is recorded, and what is not. The rest is Spring Boot's own setup (management.* in application.yml). */
@Configuration
class TracingConfig {

    /** Envoy decides which requests are recorded, and every part of a trace follows that. A trace is whole or not there. */
    @Bean
    Sampler sampler(@Value("${management.tracing.sampling.probability}") double share) {
        return Sampler.parentBased(new OnlyRequests(Sampler.traceIdRatioBased(share)));
    }

    /** Some 30 jobs run up to ten times a second. Each run would be a trace of its own, and nobody would find a ride among them. */
    private record OnlyRequests(Sampler share) implements Sampler {

        @Override
        public SamplingResult shouldSample(Context parent, String traceId, String name, SpanKind kind, Attributes attributes, List<LinkData> links) {
            return kind == SpanKind.SERVER ? share.shouldSample(parent, traceId, name, kind, attributes, links) : SamplingResult.drop();
        }

        @Override
        public String getDescription() {
            return "OnlyRequests{" + share.getDescription() + "}";
        }
    }

    @Bean
    SpanExporters spanExporters(ObjectProvider<SpanExporter> exporters) {
        return SpanExporters.of(exporters.orderedStream().map(CleanSpans::new).toList());
    }

    /** Spring Security would add seven spans to every request: before and after each filter chain, and every decision. */
    @Bean
    SecurityObservationSettings securityObservations() {
        return SecurityObservationSettings.noObservations();
    }
}
