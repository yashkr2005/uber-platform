package com.uber.gateway;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.google.protobuf.Timestamp;
import com.uber.common.tls.InternalTls;
import com.uber.grpc.dispatch.v1.DeliveryStatus;
import com.uber.grpc.dispatch.v1.EndSessionRequest;
import com.uber.grpc.dispatch.v1.LocationGatewayServiceGrpc;
import com.uber.grpc.dispatch.v1.LocationGatewayServiceGrpc.LocationGatewayServiceBlockingStub;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.SyncTripTrackingRequest;
import io.grpc.ConnectivityState;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.trace.Tracer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.SslManagerBundle;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Talks to location-gateway, which holds the phones' WebSockets: shows a driver an
 * offer, tells somebody that their trip has changed, switches the live position on
 * and off, closes the socket of somebody who was logged out.
 *
 * <p>A phone is connected to one pod. Which one is in Redis ({@code ws:conn:{user}},
 * written by the gateway). Every call has a time limit, so a pod that hangs costs a
 * fraction of a second and not the whole search for a driver.
 *
 * <p>The IDs of user and trip may be logged, the request never: it holds
 * positions, names and the ride PIN, and protobuf's toString() prints them all.
 */
@Component
public class GatewayClient {

    private static final Logger log = LoggerFactory.getLogger(GatewayClient.class);
    /** The address comes from Redis and gets our token: only host:port, nothing that gRPC reads as another scheme. */
    private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._-]{1,253}:[0-9]{1,5}|\\[[0-9a-fA-F:]{2,45}]:[0-9]{1,5}");
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    public enum Delivery {
        /** It has left for the phone. */
        DELIVERED,
        /** No connection, too slow, or too late. */
        NOT_REACHED,
        /** The gateway or Redis did not answer: nobody knows whether the phone is there. */
        FAILED
    }

    private final GatewayProperties properties;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final TracedCalls traced;
    private final SslBundles certificates;
    private final Metadata token = new Metadata();
    /** One connection per pod, shared by all calls. Pods come and go: closed after 10 minutes without a call. */
    private final Cache<String, ManagedChannel> channels = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(10))
            .evictionListener((String address, ManagedChannel channel, RemovalCause cause) -> channel.shutdown())
            .build();

    public GatewayClient(GatewayProperties properties, StringRedisTemplate redis, Tracer tracer, MeterRegistry meters, SslBundles certificates) {
        this.properties = properties;
        this.redis = redis;
        this.traced = new TracedCalls(tracer);
        this.meters = meters;
        this.certificates = certificates;
        // A connection keeps the certificate it was opened with. The next call opens a new one; running calls end in peace.
        certificates.addBundleUpdateHandler(InternalTls.BUNDLE, renewed -> List.copyOf(channels.asMap().keySet()).forEach(this::closeChannel));
        token.put(AUTHORIZATION, "Bearer " + properties.grpcToken());
        for (String method : new String[]{"offer", "event", "tracking", "end_session"}) {   // all from the start: a graph shows 0, not a gap
            timer(method, "delivered");
            timer(method, "failed");
        }
    }

    /** The very first call loads hundreds of classes and connects, which takes longer than the time limit. Not with a rider waiting. */
    @EventListener(ApplicationReadyEvent.class)
    void connectEarly() {
        channels.get(properties.address(), this::connect).getState(true);
    }

    /**
     * gRPC waits longer after each try to connect that failed, up to two minutes, also when it only did not know the name.
     * So a gateway that had been away for a while was back, and nobody's phone heard anything for another minute.
     */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    void tryAgainSoon() {
        channels.asMap().values().stream().filter(channel -> channel.getState(false) == ConnectivityState.TRANSIENT_FAILURE)
                .forEach(ManagedChannel::resetConnectBackoff);
    }

    public Delivery offer(PushRideOfferRequest offer) {
        return push("offer", offer.getDriverId(), gateway -> gateway.pushRideOffer(offer).getStatus());
    }

    public Delivery event(PushTripEventRequest event) {
        return push("event", event.getTargetUserId(), gateway -> gateway.pushTripEvent(event).getStatus());
    }

    /**
     * Lets the rider see the driver's live position, or ends that.
     *
     * @return false when no gateway confirmed it: repeat it. A start that was refused because
     *         the trip has ended counts as confirmed.
     */
    public boolean track(UUID tripId, UUID driverId, UUID riderId, boolean active) {
        SyncTripTrackingRequest request = SyncTripTrackingRequest.newBuilder().setTripId(tripId.toString())
                .setDriverId(driverId.toString()).setRiderId(riderId == null ? "" : riderId.toString()).setActive(active).build();
        // The gateway writes it into Redis, so every pod can do it. The one with the driver's phone on it is certainly there;
        // the fixed address may be that of a pod that has just stopped, and the rider saw no car until the next check.
        return Stream.concat(phoneOf(driverId), Stream.of(properties.address())).distinct()
                .anyMatch(address -> call("tracking", address, gateway -> {
                    gateway.syncTripTracking(request);
                    return Delivery.DELIVERED;
                }) == Delivery.DELIVERED);
    }

    private Stream<String> phoneOf(UUID userId) {
        try {
            return podOf(userId.toString()).stream();
        } catch (DataAccessException e) {
            return Stream.empty();
        }
    }

    /**
     * Closes the user's socket if it belongs to a login that is older than this generation.
     * If it fails, the gateway finds out by itself within 20 s.
     */
    public Delivery endSession(UUID userId, long generation) {
        EndSessionRequest request = EndSessionRequest.newBuilder().setUserId(userId.toString()).setGeneration(generation).build();
        return push("end_session", request.getUserId(), gateway -> gateway.endSession(request).getStatus());
    }

    public static Timestamp time(long unixMillis) {
        return Timestamp.newBuilder().setSeconds(Math.floorDiv(unixMillis, 1000L)).setNanos(Math.floorMod(unixMillis, 1000) * 1_000_000).build();
    }

    private Delivery push(String method, String userId, Function<LocationGatewayServiceBlockingStub, DeliveryStatus> send) {
        Optional<String> pod;
        try {
            pod = podOf(userId);
        } catch (DataAccessException e) {
            count(method, Delivery.FAILED, 0);
            return Delivery.FAILED;
        }
        if (pod.isEmpty()) {
            count(method, Delivery.NOT_REACHED, 0);
            return Delivery.NOT_REACHED;
        }
        return call(method, pod.get(), gateway ->
                send.apply(gateway) == DeliveryStatus.DELIVERY_STATUS_DELIVERED ? Delivery.DELIVERED : Delivery.NOT_REACHED);
    }

    /** {@code "<address> <connection> <since>"}, gone when the phone is not connected. */
    private Optional<String> podOf(String userId) {
        String entry = redis.opsForValue().get("ws:conn:{" + userId + "}");
        return Optional.ofNullable(entry).map(e -> e.split(" ", 2)[0]).filter(a -> ADDRESS.matcher(a).matches());
    }

    private Delivery call(String method, String address, Function<LocationGatewayServiceBlockingStub, Delivery> work) {
        long started = System.nanoTime();
        Delivery result = Delivery.FAILED;
        ManagedChannel channel = channels.get(address, this::connect);
        // The first call to a pod has to connect first. With the short limit, the first driver on every new pod got their offer late.
        Duration limit = channel.getState(true) == ConnectivityState.READY ? properties.timeout() : properties.connectTimeout();
        try {
            result = work.apply(LocationGatewayServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token), traced)
                    .withDeadlineAfter(limit.toMillis(), TimeUnit.MILLISECONDS));
        } catch (StatusRuntimeException e) {
            // The code only: a description can repeat what was sent.
            Status.Code code = e.getStatus().getCode();
            log.atWarn().addKeyValue("method", method).addKeyValue("gateway", address).addKeyValue("code", code).log("gateway_call_failed");
        }
        count(method, result, System.nanoTime() - started);
        return result;
    }

    /**
     * Encrypted, and both sides show a certificate. The address in Redis is that of a pod; its
     * certificate says "location-gateway". So whoever writes another address into Redis gets
     * neither our token nor a single offer. Transport comes from grpc-netty-shaded.
     */
    private ManagedChannel connect(String address) {
        SslManagerBundle own = InternalTls.of(certificates).getManagers();
        return Grpc.newChannelBuilder(address, TlsChannelCredentials.newBuilder().keyManager(own.getKeyManagers()).trustManager(own.getTrustManagers()).build())
                .overrideAuthority("location-gateway")
                .keepAliveTime(30, TimeUnit.SECONDS)   // notices a pod that vanished without a goodbye
                .keepAliveTimeout(5, TimeUnit.SECONDS)
                .maxInboundMessageSize(16 * 1024)
                .build();
    }

    private void closeChannel(String address) {
        ManagedChannel channel = channels.asMap().remove(address);
        if (channel != null) {
            channel.shutdown();
        }
    }

    private void count(String method, Delivery result, long nanos) {
        timer(method, result.name().toLowerCase(Locale.ROOT)).record(nanos, TimeUnit.NANOSECONDS);
    }

    private Timer timer(String method, String result) {
        return Timer.builder("gateway.calls").description("Calls to location-gateway by result")
                .tag("method", method).tag("result", result)
                .serviceLevelObjectives(Duration.ofMillis(5), Duration.ofMillis(25), Duration.ofMillis(100), Duration.ofMillis(300))
                .register(meters);
    }

    @PreDestroy
    void close() {
        channels.asMap().values().forEach(ManagedChannel::shutdown);
    }
}
