package com.uber.common.tracing;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;
import java.util.List;

/**
 * The last door before spans leave this program. Libraries write the message and the stack
 * trace of an exception into them, and a message can hold anything: a row of the database, a
 * phone number. The class of the exception stays as an attribute, and the message is in the log.
 *
 * <p>Health checks and the reading of metrics are left out.
 */
record CleanSpans(SpanExporter next) implements SpanExporter {

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        List<SpanData> clean = spans.stream().filter(span -> !span.getName().contains("/actuator")).<SpanData>map(Clean::new).toList();
        return clean.isEmpty() ? CompletableResultCode.ofSuccess() : next.export(clean);
    }

    @Override
    public CompletableResultCode flush() {
        return next.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return next.shutdown();
    }

    private static final class Clean extends DelegatingSpanData {

        private Clean(SpanData span) {
            super(span);
        }

        @Override
        public List<EventData> getEvents() {
            return List.of();
        }

        @Override
        public int getTotalRecordedEvents() {
            return 0;
        }

        @Override
        public StatusData getStatus() {
            return StatusData.create(super.getStatus().getStatusCode(), "");
        }
    }
}
