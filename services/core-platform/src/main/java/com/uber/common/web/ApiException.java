package com.uber.common.web;

import org.springframework.http.HttpStatus;

/**
 * An expected failure with a stable, machine-readable {@code code} (e.g.
 * CAPTCHA_REQUIRED). ApiExceptionHandler turns it into an RFC 9457
 * application/problem+json answer. No stack trace: these are not bugs.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
