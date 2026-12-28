package com.uber.gateway;

import com.uber.common.tls.InternalTls;
import com.uber.gateway.GatewayClient.Delivery;
import com.uber.grpc.dispatch.v1.DeliveryStatus;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.support.AsAdmin;
import com.uber.support.Certificates;
import com.uber.support.FakeGateway;
import com.uber.support.IntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Calls to location-gateway: what a phone, a pod and Redis can do to them. */
@ExtendWith(OutputCaptureExtension.class)
class GatewayClientIT extends IntegrationTest {

    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    SslBundles certificates;

    UUID driver = UUID.randomUUID();
    GatewayClient client;

    @BeforeEach
    void setUp() {
        GATEWAY.reset();
        client = client(GATEWAY.address(), FakeGateway.TOKEN);
        client.track(UUID.randomUUID(), driver, driver, true);   // connected, as in a running app
    }

    private GatewayClient client(String address, String token) {
        return new GatewayClient(new GatewayProperties(address, token, Duration.ofMillis(300), Duration.ofSeconds(1)), redis,
                OpenTelemetry.noop().getTracer("it"), new SimpleMeterRegistry(), certificates);
    }

    private PushRideOfferRequest offer() {
        return PushRideOfferRequest.newBuilder().setOfferId(UUID.randomUUID().toString()).setDriverId(driver.toString()).setDropLat(12.345678).build();
    }

    private void connectedTo(String entry) {
        redis.opsForValue().set("ws:conn:{" + driver + "}", entry, Duration.ofMinutes(1));
    }

    @Test
    void theCallGoesToThePodThatHoldsThePhone() {
        assertThat(client.offer(offer())).as("nobody there").isEqualTo(Delivery.NOT_REACHED);
        connectedTo(GATEWAY.address() + " c1 1790000000000");
        assertThat(client.offer(offer())).isEqualTo(Delivery.DELIVERED);
        GATEWAY.delivery = o -> DeliveryStatus.DELIVERY_STATUS_OFFLINE;
        assertThat(client.offer(offer())).as("left a moment ago").isEqualTo(Delivery.NOT_REACHED);
        assertThat(GATEWAY.offers).hasSize(2);
    }

    @Test
    void aPodThatIsGoneOrHangsCostsAFractionOfASecond(CapturedOutput log) {
        connectedTo("127.0.0.1:1 c1 1790000000000");
        long started = System.nanoTime();
        assertThat(client.offer(offer())).isEqualTo(Delivery.FAILED);
        connectedTo(GATEWAY.address() + " c1 1790000000000");
        GATEWAY.delivery = o -> null;
        assertThat(client.offer(offer())).isEqualTo(Delivery.FAILED);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        assertThat(log).contains("DEADLINE_EXCEEDED").doesNotContain("12.345678");
    }

    /** Found in the first ride with two real pods: connecting took longer than the 300 ms of a call, and the driver got the offer late. */
    @Test
    void theFirstCallToAPodHasTimeToConnect() throws Exception {
        try (ServerSocket door = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> letInSlowly(door));
            connectedTo("127.0.0.1:" + door.getLocalPort() + " c1 1790000000000");
            assertThat(client.offer(offer())).isEqualTo(Delivery.DELIVERED);
            GATEWAY.delivery = o -> null;
            long started = System.nanoTime();
            assertThat(client.offer(offer())).as("connected now, and the pod hangs").isEqualTo(Delivery.FAILED);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(700));
        }
    }

    /** Found with two copies of everything: the gateway had been up for 26 s, and riders still heard nothing. */
    @Test
    void aPodThatWasAwayIsUsedAgainAtOnce() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        connectedTo("127.0.0.1:" + port + " c1 1790000000000");
        for (long until = System.currentTimeMillis() + 8_000; System.currentTimeMillis() < until; Thread.sleep(200)) {
            assertThat(client.offer(offer())).isEqualTo(Delivery.FAILED);
        }
        try (ServerSocket door = new ServerSocket(port, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> letInSlowly(door));
            long back = System.nanoTime();
            client.tryAgainSoon();   // in the app: every second
            while (client.offer(offer()) != Delivery.DELIVERED) {
                assertThat(Duration.ofNanos(System.nanoTime() - back)).as("by itself gRPC would wait for seven seconds by now").isLessThan(Duration.ofSeconds(3));
                Thread.sleep(50);
            }
        }
    }

    /** Found with two copies of everything: the one at the fixed address had stopped, and the rider did not see the car. */
    @Test
    void thePositionIsSwitchedOnByAnyPodThatIsThere() {
        GatewayClient fixedOneIsGone = client("127.0.0.1:1", FakeGateway.TOKEN);
        assertThat(fixedOneIsGone.track(UUID.randomUUID(), driver, driver, true)).as("nobody there at all").isFalse();
        connectedTo(GATEWAY.address() + " c1 1790000000000");
        assertThat(fixedOneIsGone.track(UUID.randomUUID(), driver, driver, true)).as("the driver's own pod").isTrue();
        connectedTo("127.0.0.1:1 c1 1790000000000");
        assertThat(client.track(UUID.randomUUID(), driver, driver, true)).as("the driver's pod has just stopped").isTrue();
    }

    /** The way to the gateway, but the first half second nothing gets through. */
    private static void letInSlowly(ServerSocket door) {
        try {
            Socket phone = door.accept();
            Thread.sleep(500);
            String[] to = GATEWAY.address().split(":");
            Socket pod = new Socket(to[0], Integer.parseInt(to[1]));
            Thread.ofVirtual().start(() -> copy(pod, phone));
            copy(phone, pod);
        } catch (IOException | InterruptedException e) {
            // the test is over
        }
    }

    private static void copy(Socket from, Socket to) {
        try (from; to) {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException e) {
            // closed
        }
    }

    @Test
    void withoutTheTokenNothingWorks(CapturedOutput log) {
        connectedTo(GATEWAY.address() + " c1 1790000000000");
        GatewayClient wrong = client(GATEWAY.address(), "wrong-token-1234567890");
        assertThat(wrong.track(UUID.randomUUID(), driver, driver, true)).isFalse();
        assertThat(wrong.offer(offer())).isEqualTo(Delivery.FAILED);
        assertThat(GATEWAY.offers).isEmpty();
        assertThat(log).contains("UNAUTHENTICATED").doesNotContain("wrong-token");
        assertThat(new GatewayProperties("a:1", "wrong-token-1234567890", Duration.ofMillis(300), Duration.ofSeconds(1)).toString()).doesNotContain("wrong-token");
    }

    /** Somebody writes an address of their own into Redis, and even has a certificate of ours, that of another service. */
    @Test
    void anotherServiceInPlaceOfTheGatewayGetsNeitherTokenNorOffer() {
        FakeGateway impostor = FakeGateway.start("redis");
        try {
            connectedTo(impostor.address() + " c1 1790000000000");
            assertThat(client.offer(offer())).isEqualTo(Delivery.FAILED);
            assertThat(impostor.lastCaller).as("nothing was sent").isNull();
        } finally {
            impostor.stop();
        }
    }

    /** A pod runs for longer than its certificate is valid. (The next one has another name here, to tell them apart.) */
    @Test
    void afterARenewalTheNextCallShowsTheNewCertificate() {
        DefaultSslBundleRegistry own = new DefaultSslBundleRegistry(InternalTls.BUNDLE, Certificates.bundle("core-platform"));
        GatewayClient longRunning = new GatewayClient(new GatewayProperties(GATEWAY.address(), FakeGateway.TOKEN, Duration.ofMillis(300), Duration.ofSeconds(1)), redis,
                OpenTelemetry.noop().getTracer("it"), new SimpleMeterRegistry(), own);
        assertThat(longRunning.track(UUID.randomUUID(), driver, driver, true)).isTrue();
        assertThat(GATEWAY.lastCaller).contains("CN=core-platform");
        own.updateBundle(InternalTls.BUNDLE, Certificates.bundle("kafka"));
        assertThat(longRunning.track(UUID.randomUUID(), driver, driver, true)).isTrue();
        assertThat(GATEWAY.lastCaller).contains("CN=kafka");
        longRunning.close();
    }

    /** Our token goes wherever this address points. */
    @Test
    void anAddressThatIsNoHostAndPortIsNotCalled() {
        for (String bad : new String[]{"", " ", "unix:///var/run/docker.sock c1 1", "dns://evil/x:1 c1 1", "a:b c1 1", "host c1 1", "http://x:80 c1 1", "x:80/path c1 1"}) {
            connectedTo(bad);
            assertThat(client.offer(offer())).as(bad).isEqualTo(Delivery.NOT_REACHED);
        }
        connectedTo("[::1]:1 c1 1790000000000");
        assertThat(client.offer(offer())).as("an IPv6 pod is called, but nobody is there").isEqualTo(Delivery.FAILED);
    }

    @Test
    void timesAreExact() {
        assertThat(GatewayClient.time(1_790_000_000_123L).getSeconds()).isEqualTo(1_790_000_000L);
        assertThat(GatewayClient.time(1_790_000_000_123L).getNanos()).isEqualTo(123_000_000);
    }
}
