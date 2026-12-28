package com.uber.common.web;

import com.uber.common.resilience.Outages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.util.DisconnectedClientHelper;

import java.util.List;
import java.util.Map;

/**
 * Turns exceptions into problem+json answers (see ProblemResponses). Framework
 * errors (bad JSON, wrong method, ...) keep Spring's status and get a code derived
 * from it. Error bodies never echo the rejected input: it may be a password.
 *
 * <p>Every 503 carries Retry-After, so apps back off instead of hammering a
 * service that is already struggling.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** Long enough for Redis or the database to fail over to a replica. */
    static final String DEPENDENCY_RETRY_AFTER_SECONDS = "5";
    /** AUTH_BUSY: password hashing queues drain within a second. */
    static final String BUSY_RETRY_AFTER_SECONDS = "1";

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handle(ApiException e) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(e.status());
        if (e.status() == HttpStatus.SERVICE_UNAVAILABLE) {
            response.header(HttpHeaders.RETRY_AFTER, BUSY_RETRY_AFTER_SECONDS);
        }
        return response.body(ProblemResponses.problem(e.status(), e.code(), e.getMessage()));
    }

    /**
     * Redis or the database is unreachable or too slow: a quick, clear 503, not a
     * 500 with a stack trace. Redis: connection refused or the 500 ms command
     * timeout. Database: no connection within Hikari's 2 s, when a query starts
     * (CannotCreateTransactionException) or inside one.
     */
    @ExceptionHandler({RedisConnectionFailureException.class, DataAccessResourceFailureException.class,
            QueryTimeoutException.class, CannotCreateTransactionException.class})
    ResponseEntity<ProblemDetail> dependencyUnavailable(Exception e) {
        log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("dependency_unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, DEPENDENCY_RETRY_AFTER_SECONDS)
                .body(ProblemResponses.problem(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE",
                        "Temporarily unavailable; try again shortly"));
    }

    /**
     * Anything else is a bug: log it in full for engineers, answer the client
     * with a plain 500 in the usual format, without the exception's message (it
     * can hold SQL, host names or user data). The request_id links the two.
     *
     * <p>Spring Security's own exceptions are passed on unchanged: its filters
     * turn them into 401/403, and catching them here would make them 500s.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) throws Exception {
        if (e instanceof AccessDeniedException || e instanceof AuthenticationException) {
            throw e;
        }
        if (Outages.isOutage(e)) {   // the same, inside of another exception, or in the words of Redis
            return dependencyUnavailable(e);
        }
        log.atError().setCause(e).log("unhandled_exception");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ProblemResponses.problem(
                HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Something went wrong on our side"));
    }

    /** Which fields are wrong and why, never their values. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = ProblemResponses.problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are invalid");
        List<Map<String, String>> fields = e.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of("field", error.getField(), "message", String.valueOf(error.getDefaultMessage())))
                .toList();
        problem.setProperty("fields", fields);
        return ResponseEntity.badRequest().body(problem);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object body, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        if (DisconnectedClientHelper.isClientDisconnectedException(e)) {
            return null;   // the caller has given up: nobody is there to read an answer
        }
        if (body instanceof ProblemDetail problem) {
            if (problem.getProperties() == null || !problem.getProperties().containsKey("code")) {
                HttpStatus known = HttpStatus.resolve(status.value());
                problem.setProperty("code", known != null ? known.name() : "ERROR");
            }
            ProblemResponses.addRequestId(problem);
        }
        return super.handleExceptionInternal(e, body, headers, status, request);
    }
}
