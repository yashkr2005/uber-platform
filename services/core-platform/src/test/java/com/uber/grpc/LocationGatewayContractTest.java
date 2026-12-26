package com.uber.grpc;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Timestamp;
import com.uber.grpc.dispatch.v1.DeliveryStatus;
import com.uber.grpc.dispatch.v1.DriverAssigned;
import com.uber.grpc.dispatch.v1.LocationGatewayServiceGrpc;
import com.uber.grpc.dispatch.v1.LocationGatewayServiceGrpc.LocationGatewayServiceBlockingStub;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.grpc.dispatch.v1.PushRideOfferResponse;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.PushTripEventResponse;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks that the Java code generated from api/proto/dispatch/v1/dispatch.proto works
 * over a real gRPC call, before Core calls the real gateway (with dispatch). The server and
 * channel are in-process: same gRPC and protobuf code path as the network, no port.
 */
class LocationGatewayContractTest {

    /** Stands in for the Go gateway and records what it received. */
    static final class FakeGateway extends LocationGatewayServiceGrpc.LocationGatewayServiceImplBase {

        volatile PushRideOfferRequest gotOffer;
        volatile PushTripEventRequest gotEvent;
        volatile boolean sawDeadline;
        volatile Duration offerHandling = Duration.ZERO; // how long PushRideOffer "takes"
        final CountDownLatch stoppedBecauseCallerGaveUp = new CountDownLatch(1);

        @Override
        public void pushRideOffer(PushRideOfferRequest request, StreamObserver<PushRideOfferResponse> reply) {
            gotOffer = request;
            sawDeadline = Context.current().getDeadline() != null;

            // Work for offerHandling, unless the caller gives up first.
            CountDownLatch callerGaveUp = new CountDownLatch(1);
            Context.current().addListener(ctx -> callerGaveUp.countDown(), Runnable::run);
            try {
                if (callerGaveUp.await(offerHandling.toMillis(), MILLISECONDS)) {
                    stoppedBecauseCallerGaveUp.countDown();
                    reply.onError(Status.CANCELLED.withDescription("caller gave up").asRuntimeException());
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reply.onError(Status.CANCELLED.asRuntimeException());
                return;
            }
            reply.onNext(PushRideOfferResponse.newBuilder()
                    .setStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED)
                    .setPodId("gateway-test-0")
                    .setDeliveredAt(toTimestamp(Instant.now()))
                    .build());
            reply.onCompleted();
        }

        @Override
        public void pushTripEvent(PushTripEventRequest request, StreamObserver<PushTripEventResponse> reply) {
            gotEvent = request;
            reply.onNext(PushTripEventResponse.newBuilder()
                    .setStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED)
                    .build());
            reply.onCompleted();
        }
    }

    private FakeGateway fake;
    private Server server;
    private ManagedChannel channel;
    private LocationGatewayServiceBlockingStub gateway;

    @BeforeEach
    void start() throws IOException {
        fake = new FakeGateway();
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).addService(fake).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        gateway = LocationGatewayServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() throws InterruptedException {
        channel.shutdownNow();
        server.shutdownNow();
        channel.awaitTermination(5, SECONDS);
        server.awaitTermination(5, SECONDS);
    }

    @Test
    void rideOfferArrivesExactlyAsSent() {
        Instant expiresAt = Instant.parse("2026-12-12T18:47:15.123456789Z");
        PushRideOfferRequest sent = PushRideOfferRequest.newBuilder()
                .setOfferId("01a26b93-0000-7000-8000-000000000001")
                .setTripId("01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218")
                .setDriverId("01a26b44-75b8-7a10-9f3e-2d5c8e1b4a07")
                .setPickupLat(12.9716)
                .setPickupLng(77.5946)
                .setPickupAddress("MG Road Metro, Bengaluru")
                .setDropLat(13.1986)
                .setDropLng(77.7066)
                .setDropAddress("Kempegowda Airport T2")
                .setEstimatedFareMinorUnits(24_500L) // ₹245.00
                .setCurrency("INR")
                .setPickupEtaSeconds(240)
                .setExpiresAt(toTimestamp(expiresAt))
                .build();

        PushRideOfferResponse response = gateway.withDeadlineAfter(2, SECONDS).pushRideOffer(sent);

        assertThat(fake.gotOffer).isEqualTo(sent);
        assertThat(fake.gotOffer.getEstimatedFareMinorUnits()).isEqualTo(24_500L);
        assertThat(toInstant(fake.gotOffer.getExpiresAt()))
                .as("nanoseconds must survive")
                .isEqualTo(expiresAt);
        assertThat(fake.sawDeadline).as("the caller's deadline reached the gateway").isTrue();
        assertThat(response.getStatus()).isEqualTo(DeliveryStatus.DELIVERY_STATUS_DELIVERED);
        assertThat(response.getPodId()).isNotBlank();
    }

    @Test
    void deadlineCutsOffASlowGateway() throws InterruptedException {
        fake.offerHandling = Duration.ofSeconds(2);

        long start = System.nanoTime();
        StatusRuntimeException error = catchThrowableOfType(StatusRuntimeException.class,
                () -> gateway.withDeadlineAfter(150, MILLISECONDS)
                        .pushRideOffer(PushRideOfferRequest.newBuilder().setOfferId("slow").build()));
        Duration waited = Duration.ofNanos(System.nanoTime() - start);

        assertThat(error).as("the call must fail").isNotNull();
        assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(waited).as("caller gives up after about 150ms").isLessThan(Duration.ofSeconds(1));
        assertThat(fake.stoppedBecauseCallerGaveUp.await(1, SECONDS))
                .as("the gateway stops working once the caller has given up")
                .isTrue();
    }

    @Test
    void tripEventPayloadIsTyped() {
        gateway.withDeadlineAfter(2, SECONDS).pushTripEvent(PushTripEventRequest.newBuilder()
                .setEventId("01a26b94-0000-7000-8000-000000000002")
                .setTripId("01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218")
                .setTargetUserId("01a26b37-3958-7b55-8a21-6f0e93c7d2b4")
                .setDriverAssigned(DriverAssigned.newBuilder()
                        .setDriverName("Ravi Kumar")
                        .setVehiclePlate("KA01AB1234")
                        .setRidePin("4821"))
                .build());

        // The receiver learns what happened from the oneof case, not from a string.
        assertThat(fake.gotEvent.getEventCase()).isEqualTo(PushTripEventRequest.EventCase.DRIVER_ASSIGNED);
        assertThat(fake.gotEvent.getDriverAssigned().getRidePin()).isEqualTo("4821");
        assertThat(fake.gotEvent.hasTripCompleted()).isFalse();
    }

    @Test
    void unsetStatusIsUnspecifiedNotDelivered() {
        PushRideOfferResponse nobodySetStatus = PushRideOfferResponse.getDefaultInstance();

        assertThat(nobodySetStatus.getStatus()).isEqualTo(DeliveryStatus.DELIVERY_STATUS_UNSPECIFIED);
        assertThat(nobodySetStatus.getStatusValue()).isZero();
    }

    /**
     * A newer gateway may send a field this Core build has never heard of. The old
     * reader must keep every field it knows, and pass the new one on untouched.
     */
    @Test
    void oldReaderSurvivesANewField() throws IOException {
        PushRideOfferRequest known = PushRideOfferRequest.newBuilder()
                .setOfferId("offer-1")
                .setEstimatedFareMinorUnits(24_500L)
                .setCurrency("INR")
                .build();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        known.writeTo(bytes);
        CodedOutputStream future = CodedOutputStream.newInstance(bytes);
        future.writeString(99, "from the future"); // a field added in a later version
        future.flush();
        byte[] wire = bytes.toByteArray();

        PushRideOfferRequest got = PushRideOfferRequest.parseFrom(wire);

        assertThat(got.getOfferId()).isEqualTo("offer-1");
        assertThat(got.getEstimatedFareMinorUnits()).isEqualTo(24_500L);
        assertThat(got.getCurrency()).isEqualTo("INR");
        assertThat(got.getUnknownFields().hasField(99)).isTrue();
        assertThat(got.toByteArray()).as("the new field is passed on untouched").isEqualTo(wire);
    }

    /**
     * ride_pin must carry the "sensitive" marker. protobuf's own toString() does not
     * hide it, so this marker is what a log helper checks; losing it in an edit would
     * leak PINs into logs without any error.
     */
    @Test
    void ridePinIsMarkedSensitive() {
        var ridePin = DriverAssigned.getDescriptor().findFieldByName("ride_pin");

        assertThat(ridePin).as("DriverAssigned has a ride_pin field").isNotNull();
        assertThat(ridePin.getOptions().getDebugRedact()).as("ride_pin keeps [debug_redact = true]").isTrue();
    }

    private static Timestamp toTimestamp(Instant instant) {
        return Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }

    private static Instant toInstant(Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
    }
}
