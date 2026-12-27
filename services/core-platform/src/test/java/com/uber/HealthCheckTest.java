package com.uber;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;

class HealthCheckTest {

    @ParameterizedTest
    @CsvSource({"200, true", "503, false", "404, false"})
    void onlyAReadyAppIsHealthy(int answer, boolean healthy) throws IOException {
        HttpServer app = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        app.createContext("/", request -> {
            request.sendResponseHeaders(request.getRequestURI().getPath().equals("/actuator/health/readiness") ? answer : 200, -1);
            request.close();
        });
        app.start();
        try {
            assertThat(HealthCheck.ready("" + app.getAddress().getPort())).isEqualTo(healthy);
        } finally {
            app.stop(0);
        }
    }

    @Test
    void nobodyThereOrNoAnswerIsNotHealthy() throws IOException {
        int port;
        try (ServerSocket stuck = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {   // takes the call and says nothing
            port = stuck.getLocalPort();
            assertThat(HealthCheck.ready("" + port)).isFalse();
        }
        assertThat(HealthCheck.ready("" + port)).isFalse();
    }
}
