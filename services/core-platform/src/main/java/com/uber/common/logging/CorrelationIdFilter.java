package com.uber.common.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Gives every HTTP request an ID and writes one summary log line when it ends.
 *
 * <p>At thousands of requests per second, log lines from different requests are
 * mixed together. The ID is put in the SLF4J MDC, so every log line written
 * while handling the request (controller, service, repository) carries the same
 * {@code request_id} field, and one search in the log tool shows the whole
 * request. The ID is also returned in the {@code X-Request-Id} response header,
 * so a rider's support ticket can quote it.
 *
 * <p>It runs right after Spring's filter that begins the span of a request (at
 * {@code HIGHEST_PRECEDENCE + 1}), so the line about the request has its {@code trace_id} too.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String MDC_REQUEST_ID = "request_id";

    /**
     * A caller-supplied ID (from Envoy or the mobile app) is reused only if it is
     * short and made of safe characters. Anything else is replaced, so a hostile
     * header cannot inject fake log content or break the response header.
     */
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private static final Logger log = LoggerFactory.getLogger(CorrelationIdFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId = resolveRequestId(request.getHeader(REQUEST_ID_HEADER));
        MDC.put(MDC_REQUEST_ID, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);

        long startNanos = System.nanoTime();
        boolean failed = false;
        try {
            filterChain.doFilter(request, response);
        } catch (Throwable t) {
            failed = true;
            throw t;
        } finally {
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
            // An exception that escapes the chain is turned into a 500 by the
            // container only after this filter returns, so at this point
            // response.getStatus() would still say 200.
            int status = failed ? HttpServletResponse.SC_INTERNAL_SERVER_ERROR : response.getStatus();

            // Path only, never the query string, headers or body: those can hold
            // tokens or personal data.
            log.atInfo()
                    .addKeyValue("http_method", request.getMethod())
                    .addKeyValue("http_path", request.getRequestURI())
                    .addKeyValue("http_status", status)
                    .addKeyValue("duration_ms", durationMs)
                    .log("http_request_completed");

            // Remove only our key: other MDC entries (e.g. trace IDs added by
            // tracing) belong to someone else.
            MDC.remove(MDC_REQUEST_ID);
        }
    }

    static String resolveRequestId(String incoming) {
        if (incoming != null && SAFE_REQUEST_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }
}
