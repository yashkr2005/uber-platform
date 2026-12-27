package com.uber.common.tls;

import com.uber.common.web.FewConnections;
import com.uber.support.Certificates;
import com.uber.support.Road;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;
import org.springframework.boot.ssl.pem.PemSslStoreDetails;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The door of core-platform, with the settings of production: who gets in, and what happens
 * when a certificate is renewed while the app runs. Behind the door there is only a servlet
 * that says hello; the other integration tests go past it.
 */
class EncryptedConnectionsIT {

    private static final String KEYS = "/.well-known/jwks.json";

    @TempDir
    static Path tls;
    static ConfigurableApplicationContext app;
    static int port;
    static final Set<Integer> CONNECTIONS = ConcurrentHashMap.newKeySet();
    /** Opens once so many requests are inside at the same moment. */
    static volatile CountDownLatch together = new CountDownLatch(0);

    /** Not annotated: the real app looks for its parts under com.uber, and in tests it sees this class too. */
    @ImportAutoConfiguration({SslAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class, KafkaAutoConfiguration.class})
    @Import({InternalTls.class, FewConnections.class})
    static class OnlyTheDoor {
        @Bean
        MeterRegistry meters() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ServletRegistrationBean<HttpServlet> hello() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    CONNECTIONS.add(request.getRemotePort());
                    if (request.getRequestURI().equals("/together")) {
                        together.countDown();
                        try {
                            together.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    response.getWriter().print("hello");
                }
            }, "/*");
        }
    }

    @BeforeAll
    static void open() throws IOException {
        put("core-platform");
        app = new SpringApplicationBuilder(OnlyTheDoor.class)   // reads the real application.yml
                .run("--server.port=0", "--TLS_DIR=" + tls, "--spring.ssl.bundle.watch.file.quiet-period=100ms");
        port = app.getBean(Environment.class).getRequiredProperty("local.server.port", Integer.class);
    }

    @AfterAll
    static void close() {
        app.close();
    }

    /** As issue.sh does: each file is replaced in one step. */
    private static void put(String certificate) throws IOException {
        for (String file : new String[]{"ca.crt", "tls.key", "tls.crt"}) {
            Path next = Files.copy(Certificates.dir(certificate).resolve(file), tls.resolve(file + ".new"), StandardCopyOption.REPLACE_EXISTING);
            Files.move(next, tls.resolve(file), StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private static HttpResponse<String> get(SSLContext as, String path) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().sslContext(as).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static SSLContext as(String service) {
        return Certificates.bundle(service).createSslContext();
    }

    @Test
    void envoyGetsInWithTls13() throws Exception {
        HttpResponse<String> answer = get(as("envoy"), "/api/v1/me");
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).isEqualTo("hello");
        assertThat(answer.sslSession().orElseThrow().getProtocol()).isEqualTo("TLSv1.3");
    }

    /**
     * With one connection per request, every request that took too long would cost a new encrypted
     * connection, just when the app is slow already.
     */
    @Test
    void allRequestsOfEnvoyShareOneConnection() throws Exception {
        try (HttpClient envoy = HttpClient.newBuilder().sslContext(as("envoy")).build()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/together")).build();
            CONNECTIONS.clear();
            assertThat(envoy.send(request, HttpResponse.BodyHandlers.ofString()).version()).isEqualTo(HttpClient.Version.HTTP_2);

            together = new CountDownLatch(200);
            var answers = IntStream.range(0, 200).mapToObj(i -> envoy.sendAsync(request, HttpResponse.BodyHandlers.ofString())).toList();
            assertThat(together.await(20, TimeUnit.SECONDS)).as("200 requests are being worked on at the same time").isTrue();
            for (var answer : answers) {
                assertThat(answer.get(20, TimeUnit.SECONDS).body()).isEqualTo("hello");
            }

            // Envoy gives up on what takes too long. That must not end the connection with all the others on it.
            together = new CountDownLatch(1_000_000);
            for (int round = 0; round < 6; round++) {
                var givenUp = IntStream.range(0, 50).mapToObj(i -> envoy.sendAsync(request, HttpResponse.BodyHandlers.ofString())).toList();
                Thread.sleep(50);
                givenUp.forEach(answer -> answer.cancel(true));
            }
            while (together.getCount() > 0) {
                together.countDown();
            }
            assertThat(envoy.send(request, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("hello");
            assertThat(CONNECTIONS).as("connections for 502 requests").hasSize(1);
        }
    }

    @Test
    void whoShowsNoCertificateOrAForeignOneGetsNoAnswer() {
        SSLContext nobody = SslBundle.of(new PemSslStoreBundle(null,
                PemSslStoreDetails.forCertificate(Certificates.authority().toUri().toString()))).createSslContext();
        assertThatThrownBy(() -> get(nobody, "/api/v1/me")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> get(nobody, KEYS)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> get(as(Certificates.IMPOSTOR), "/api/v1/me")).as("says envoy, signed by somebody else").isInstanceOf(IOException.class);
    }

    @Test
    void withoutEncryptionThereIsOnlyAnError() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
                    .version(HttpClient.Version.HTTP_1_1).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(answer.statusCode()).isEqualTo(400);
            assertThat(answer.body()).doesNotContain("hello");
        }
    }

    @Test
    void olderVersionsOfTlsAreRefused() throws Exception {
        try (SSLSocket old = (SSLSocket) as("envoy").getSocketFactory().createSocket("localhost", port)) {
            old.setEnabledProtocols(new String[]{"TLSv1.2"});
            assertThatThrownBy(old::startHandshake).isInstanceOf(SSLException.class);
        }
    }

    /** Every service of ours has a certificate of our authority. That alone opens nothing. */
    @Test
    void theOthersReachWhatTheyNeedAndNothingElse() throws Exception {
        Counter refused = app.getBean(MeterRegistry.class).get("internal.calls.refused").counter();
        double before = refused.count();
        assertThat(get(as("location-gateway"), KEYS).body()).isEqualTo("hello");
        assertThat(refused.count()).isEqualTo(before);
        for (String path : new String[]{"/api/v1/me", "/api/v1/auth/login", KEYS + "/", KEYS + ";x=/api/v1/me", "//.well-known/jwks.json", "/api/v1/..%2f..%2f.well-known/jwks.json"}) {
            assertThat(get(as("location-gateway"), path).statusCode()).as(path).isIn(400, 403);
        }
        for (String service : new String[]{"redis", "kafka", "pgbouncer", "core-platform"}) {
            assertThat(get(as(service), KEYS).statusCode()).as(service).isEqualTo(403);
            assertThat(get(as(service), "/api/v1/me").statusCode()).as(service).isEqualTo(403);
        }
        assertThat(refused.count() - before).as("each one is counted: there is an alert on it").isGreaterThanOrEqualTo(8);
    }

    /** After 60 days the files are replaced. Nobody restarts anything, and after 90 days everything still works. */
    @Test
    void aRenewedCertificateIsShownWithoutARestart() throws Exception {
        CurrentCertificate kafka = new CurrentCertificate();
        kafka.configure(Map.of(CurrentCertificate.BUNDLES, app.getBean(SslBundles.class)));
        BigInteger first = shownByTomcat();
        assertThat(shownTo("envoy", kafka)).isEqualTo(first);
        put(Certificates.RENEWED);
        try {
            Road.await("the new certificate", () -> !shownByTomcat().equals(first));
            assertThat(shownTo("envoy", kafka)).as("a new connection to Kafka").isEqualTo(shownByTomcat()).isNotEqualTo(first);
            assertThat(get(as("envoy"), "/api/v1/me").statusCode()).isEqualTo(200);
        } finally {
            put("core-platform");
            Road.await("the first one again", () -> shownByTomcat().equals(first));
        }
    }

    /** Kafka's client checks who answers: another service cannot take the broker's place. */
    @Test
    void kafkaIsOnlyWhoHasItsName() {
        CurrentCertificate kafka = new CurrentCertificate();
        kafka.configure(Map.of(CurrentCertificate.BUNDLES, app.getBean(SslBundles.class)));
        assertThatThrownBy(() -> handshake(kafka.createClientSslEngine("kafka", 29092, "https"), as("redis"))).isInstanceOf(SSLHandshakeException.class)
                .hasMessageContaining("kafka");
        assertThatThrownBy(() -> handshake(kafka.createClientSslEngine("localhost", 9092, "https"), as(Certificates.IMPOSTOR))).isInstanceOf(SSLHandshakeException.class);
    }

    private static BigInteger shownByTomcat() {
        try {
            return serial(get(as("envoy"), "/").sslSession().orElseThrow().getPeerCertificates()[0]);
        } catch (IOException e) {
            return BigInteger.ZERO;   // both files are being replaced: the old key does not fit the new certificate
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BigInteger shownTo(String server, CurrentCertificate client) throws SSLException {
        return serial(handshake(client.createClientSslEngine("localhost", 9092, "https"), as(server)).getSession().getPeerCertificates()[0]);
    }

    private static BigInteger serial(Certificate certificate) {
        return ((X509Certificate) certificate).getSerialNumber();
    }

    /** Both sides in this thread, with two buffers for a network. Returns the side of the server. */
    private static SSLEngine handshake(SSLEngine client, SSLContext context) throws SSLException {
        SSLEngine server = context.createSSLEngine();
        server.setUseClientMode(false);
        SSLParameters needsCertificate = server.getSSLParameters();
        needsCertificate.setNeedClientAuth(true);
        server.setSSLParameters(needsCertificate);
        ByteBuffer toServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer toClient = ByteBuffer.allocate(64 * 1024);
        client.beginHandshake();
        for (int i = 0; i < 100 && (handshaking(client) || handshaking(server)); i++) {
            step(client, toClient, toServer);
            step(server, toServer, toClient);
        }
        assertThat(handshaking(server)).as("the handshake has ended").isFalse();
        return server;
    }

    private static boolean handshaking(SSLEngine engine) {
        return engine.getHandshakeStatus() != HandshakeStatus.NOT_HANDSHAKING;
    }

    private static void step(SSLEngine engine, ByteBuffer in, ByteBuffer out) throws SSLException {
        switch (engine.getHandshakeStatus()) {
            case NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), out);
            case NEED_UNWRAP, NOT_HANDSHAKING -> {
                in.flip();
                if (in.hasRemaining()) {
                    engine.unwrap(in, ByteBuffer.allocate(64 * 1024));
                }
                in.compact();
            }
            default -> {
                for (Runnable task = engine.getDelegatedTask(); task != null; task = engine.getDelegatedTask()) {
                    task.run();
                }
            }
        }
    }
}
