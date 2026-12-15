package com.uber.common.web;

import com.uber.common.logging.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One error format everywhere: RFC 9457 application/problem+json with two extra
 * fields, a stable machine-readable {@code code} (e.g. CAPTCHA_REQUIRED) and the
 * {@code request_id} to quote to support.
 */
public final class ProblemResponses {

    private ProblemResponses() {
    }

    public static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        addRequestId(problem);
        return problem;
    }

    public static void addRequestId(ProblemDetail problem) {
        String requestId = MDC.get(CorrelationIdFilter.MDC_REQUEST_ID);
        if (requestId != null) {
            problem.setProperty("request_id", requestId);
        }
    }

    /** For errors raised outside Spring MVC (Spring Security's filters). */
    public static void write(HttpServletResponse response, JsonMapper json, HttpStatus status, String code, String detail)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("code", code);
        String requestId = MDC.get(CorrelationIdFilter.MDC_REQUEST_ID);
        if (requestId != null) {
            body.put("request_id", requestId);
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(json.writeValueAsString(body));
    }
}
