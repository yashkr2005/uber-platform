package com.uber.common.web;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutgoingHttpTest {

    /** A connection that a router on the way has forgotten: it looks open, and nothing comes back. */
    @Test
    void aConnectionThatHangsCostsOneCall() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")); HttpClient client = OutgoingHttp.client(Duration.ofSeconds(5))) {
            Thread.startVirtualThread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket connection = server.accept();
                        int answers = connections.incrementAndGet() == 1 ? 1 : Integer.MAX_VALUE;   // the first one falls silent
                        Thread.startVirtualThread(() -> answer(connection, answers));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/")).timeout(Duration.ofMillis(700)).build();
            assertThat(client.version()).as("one connection for all calls would be HTTP/2").isEqualTo(HttpClient.Version.HTTP_1_1);
            assertThat(client.send(request, BodyHandlers.ofString()).body()).isEqualTo("ok");
            assertThatThrownBy(() -> client.send(request, BodyHandlers.ofString())).isInstanceOf(HttpTimeoutException.class);
            assertThat(client.send(request, BodyHandlers.ofString()).body()).as("on a new connection").isEqualTo("ok");
            assertThat(connections.get()).isEqualTo(2);
        }
    }

    private static void answer(Socket connection, int times) {
        try (connection) {
            BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (line.isEmpty() && times-- > 0) {
                    connection.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                }
            }
        } catch (IOException e) {
            // the client has gone
        }
    }

    @Test
    void theLogSaysWhatWentWrongAndNothingElse() {
        IOException refused = new IOException("https://example.com/?key=ours", new UnresolvedAddressException());
        assertThat(OutgoingHttp.causeOf(new IllegalStateException("key=ours", refused))).isEqualTo("UnresolvedAddressException");
        assertThat(OutgoingHttp.causeOf(new HttpTimeoutException("key=ours"))).isEqualTo("HttpTimeoutException");
    }

    /** Whoever needs a client takes this one. */
    @Test
    void nobodyMakesOneOfTheirOwn() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            assertThat(files.filter(file -> file.toString().endsWith(".java") && !file.endsWith("OutgoingHttp.java")).filter(file -> {
                try {
                    return Files.readString(file).matches("(?s).*HttpClient\\.(newBuilder|newHttpClient)\\(.*");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            })).isEmpty();
        }
    }
}
