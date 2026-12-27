package com.uber.common.tls;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Which of our services may call which address. Tomcat has already checked that the caller's
 * certificate is from our authority, but that also has the exporter of the Kafka numbers.
 *
 * <p>Requests of people come through Envoy, which checks tokens and limits first. Whoever
 * could go past it could try passwords without a limit, and say in a header which address
 * they come from.
 *
 * <p>None of our services does that by itself, so one refused call is already an alert.
 */
class KnownCallers extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(KnownCallers.class);
    private static final String CERTIFICATES = "jakarta.servlet.request.X509Certificate";
    private static final int DNS_NAME = 2;

    private final Counter refused;

    KnownCallers(MeterRegistry meters) {
        refused = Counter.builder("internal.calls.refused").description("Calls of our own services that have no business here").register(meters);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain next) throws ServletException, IOException {
        List<String> names = namesOf(request);
        boolean known = names.contains("envoy")
                || names.contains("location-gateway") && request.getRequestURI().equals("/.well-known/jwks.json");
        if (!known) {
            refused.increment();
            log.atWarn().addKeyValue("caller", names).log("unknown_caller_refused");
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        next.doFilter(request, response);
    }

    private static List<String> namesOf(HttpServletRequest request) {
        if (!(request.getAttribute(CERTIFICATES) instanceof X509Certificate[] chain) || chain.length == 0) {
            return List.of();
        }
        try {
            Collection<List<?>> names = chain[0].getSubjectAlternativeNames();
            return names == null ? List.of() : names.stream().filter(name -> Objects.equals(name.get(0), DNS_NAME)).map(name -> (String) name.get(1)).toList();
        } catch (CertificateParsingException e) {
            return List.of();
        }
    }
}
