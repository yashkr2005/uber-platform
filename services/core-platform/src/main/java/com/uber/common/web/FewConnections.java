package com.uber.common.web;

import org.apache.catalina.Valve;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.http2.Http2Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Envoy speaks HTTP/2 with us: a few connections carry all requests side by side.
 *
 * <p>With HTTP/1.1 every request needs a connection for itself, and one that takes too long is
 * given up by closing it. The next request then has to open a new one, and since connections are
 * encrypted, that costs more than many a request: extra work just when the service is slow already.
 *
 * <p>Tomcat's defaults are made for strangers. Here only Envoy can connect ({@code KnownCallers}),
 * and Envoy decides how much gets through (circuit breaker in infra/envoy/envoy.yaml).
 */
@Component
public class FewConnections implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    /** As many as Envoy lets through to one pod, so that one connection is enough for each of its threads. */
    static final int AT_ONCE = 256;
    /** Envoy closes after 60 s without a request, and has to be the first to do so. */
    private static final Duration IDLE = Duration.ofSeconds(75);
    /**
     * Tomcat reserves twice this for every request with a body, by default 128 KB, and in a rush that
     * alone filled the memory. Our requests are a few hundred bytes; larger ones come in pieces.
     */
    private static final int BODY = 8 * 1024;

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> {
            for (var protocol : connector.findUpgradeProtocols()) {
                if (protocol instanceof Http2Protocol http2) {
                    http2.setMaxConcurrentStreams(AT_ONCE);
                    http2.setMaxConcurrentStreamExecution(AT_ONCE);   // by default 20 at a time, the others wait
                    http2.setKeepAliveTimeout(IDLE.toMillis());
                    http2.setInitialWindowSize(BODY);
                    // Many cancelled requests in a row look like an attack, and Tomcat would close the
                    // connection with all the good ones on it. Here it only means that we are slow.
                    http2.setOverheadCountFactor(0);
                    http2.setOverheadResetFactor(0);
                }
            }
        });
        // Our errors are JSON (ProblemResponses). For a request that Envoy has given up, Tomcat would
        // still write a page in HTML, and look up its texts in a JAR each time, one request after the
        // other: in a rush a third of all threads stood there.
        factory.addContextCustomizers(context -> {
            StandardHost host = (StandardHost) context.getParent();
            host.setErrorReportValveClass("");
            for (Valve valve : host.getPipeline().getValves()) {
                if (valve instanceof ErrorReportValve) {
                    host.getPipeline().removeValve(valve);
                }
            }
        });
    }
}
