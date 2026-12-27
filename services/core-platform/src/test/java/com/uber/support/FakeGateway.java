package com.uber.support;

import com.uber.grpc.dispatch.v1.DeliveryStatus;
import com.uber.grpc.dispatch.v1.EndSessionRequest;
import com.uber.grpc.dispatch.v1.EndSessionResponse;
import com.uber.grpc.dispatch.v1.LocationGatewayServiceGrpc;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.grpc.dispatch.v1.PushRideOfferResponse;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.PushTripEventResponse;
import com.uber.grpc.dispatch.v1.SyncTripTrackingRequest;
import com.uber.grpc.dispatch.v1.SyncTripTrackingResponse;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Stands in for location-gateway, on a real port, with its certificate and the same
 * check of the token. Notes every call. A test decides what the phones do: {@link #onOffer} runs
 * when an offer has reached a phone.
 */
public final class FakeGateway extends LocationGatewayServiceGrpc.LocationGatewayServiceImplBase {

    public static final String TOKEN = "it-" + UUID.randomUUID();
    private static final Metadata.Key<String> TRACEPARENT = Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    public final List<PushRideOfferRequest> offers = new CopyOnWriteArrayList<>();
    public final List<PushTripEventRequest> events = new CopyOnWriteArrayList<>();
    public final List<SyncTripTrackingRequest> tracking = new CopyOnWriteArrayList<>();
    public final List<EndSessionRequest> endedSessions = new CopyOnWriteArrayList<>();
    /** "PushRideOffer 00-..." of every call that says to which trace it belongs. */
    public final List<String> traces = new CopyOnWriteArrayList<>();
    /** What happens to an offer; null: no answer at all. */
    public volatile Function<PushRideOfferRequest, DeliveryStatus> delivery;
    /** The driver with the phone, on a thread of their own. */
    public volatile Consumer<PushRideOfferRequest> onOffer;
    /** While true, no tracking call is confirmed. */
    public volatile boolean trackingBroken;
    /** So many of the next trip events get no answer in time. */
    public final AtomicInteger failEvents = new AtomicInteger();
    /** The name in the certificate of whoever has called last. */
    public volatile String lastCaller;
    private Server server;

    private FakeGateway() {
        reset();
    }

    public static FakeGateway start() {
        return start("location-gateway");
    }

    /** @param certificate whose it shows: a test lets another service answer in its place */
    public static FakeGateway start(String certificate) {
        FakeGateway gateway = new FakeGateway();
        try {
            Path own = Certificates.dir(certificate);
            gateway.server = Grpc.newServerBuilderForPort(0, TlsServerCredentials.newBuilder()
                            .keyManager(own.resolve("tls.crt").toFile(), own.resolve("tls.key").toFile()).trustManager(Certificates.authority().toFile())
                            .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build())
                    .executor(Executors.newVirtualThreadPerTaskExecutor())
                    .addService(gateway).intercept(new ServerInterceptor() {
                        @Override
                        public <A, B> ServerCall.Listener<A> interceptCall(ServerCall<A, B> call, Metadata headers, ServerCallHandler<A, B> next) {
                            gateway.lastCaller = nameOf(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
                            if (("Bearer " + TOKEN).equals(headers.get(AUTHORIZATION))) {
                                if (headers.get(TRACEPARENT) != null) {
                                    gateway.traces.add(call.getMethodDescriptor().getBareMethodName() + " " + headers.get(TRACEPARENT));
                                }
                                return next.startCall(call, headers);
                            }
                            call.close(Status.UNAUTHENTICATED, new Metadata());
                            return new ServerCall.Listener<>() {
                            };
                        }
                    }).build().start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return gateway;
    }

    private static String nameOf(SSLSession connection) {
        try {
            return connection.getPeerPrincipal().getName();
        } catch (SSLPeerUnverifiedException e) {
            return "nobody";
        }
    }

    public void stop() {
        server.shutdownNow();
    }

    /** Every phone is reached, and no driver answers. */
    public void reset() {
        offers.clear();
        events.clear();
        tracking.clear();
        endedSessions.clear();
        traces.clear();
        delivery = offer -> DeliveryStatus.DELIVERY_STATUS_DELIVERED;
        onOffer = offer -> { };
        trackingBroken = false;
        failEvents.set(0);
    }

    public String address() {
        return "127.0.0.1:" + server.getPort();
    }

    @Override
    public void pushRideOffer(PushRideOfferRequest request, StreamObserver<PushRideOfferResponse> reply) {
        offers.add(request);
        DeliveryStatus status = delivery.apply(request);
        if (status == null) {
            return;
        }
        reply.onNext(PushRideOfferResponse.newBuilder().setStatus(status).setPodId("fake").build());
        reply.onCompleted();
        if (status == DeliveryStatus.DELIVERY_STATUS_DELIVERED) {
            Consumer<PushRideOfferRequest> phone = onOffer;
            Thread.startVirtualThread(() -> phone.accept(request));
        }
    }

    @Override
    public void pushTripEvent(PushTripEventRequest request, StreamObserver<PushTripEventResponse> reply) {
        if (failEvents.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            return;
        }
        events.add(request);
        reply.onNext(PushTripEventResponse.newBuilder().setStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED).setPodId("fake").build());
        reply.onCompleted();
    }

    @Override
    public void endSession(EndSessionRequest request, StreamObserver<EndSessionResponse> reply) {
        endedSessions.add(request);
        reply.onNext(EndSessionResponse.newBuilder().setStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED).setPodId("fake").build());
        reply.onCompleted();
    }

    @Override
    public void syncTripTracking(SyncTripTrackingRequest request, StreamObserver<SyncTripTrackingResponse> reply) {
        if (trackingBroken) {
            reply.onError(Status.UNAVAILABLE.asRuntimeException());
            return;
        }
        tracking.add(request);
        reply.onNext(SyncTripTrackingResponse.newBuilder().setAcknowledged(true).setPodId("fake").build());
        reply.onCompleted();
    }
}
