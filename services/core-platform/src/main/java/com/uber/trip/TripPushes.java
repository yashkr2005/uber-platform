package com.uber.trip;

import com.uber.common.kafka.DeadLetters;
import com.uber.common.kafka.DeadLetters.NeverWorks;
import com.uber.gateway.GatewayClient;
import com.uber.gateway.GatewayClient.Delivery;
import com.uber.grpc.dispatch.v1.CancelledBy;
import com.uber.grpc.dispatch.v1.DriverArrived;
import com.uber.grpc.dispatch.v1.DriverAssigned;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.TripCancelled;
import com.uber.grpc.dispatch.v1.TripCompleted;
import com.uber.grpc.dispatch.v1.TripStarted;
import com.uber.trip.TripViews.DriverCard;
import com.uber.trip.TripViews.Pickup;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Shows every change of a trip on the phones of the people it concerns, by reading
 * the topic trip.events.
 *
 * <p>Whoever made the change is not told: their app has the answer to its request.
 * A phone that is not connected gets nothing here. It asks for the current state
 * when it is back (GET /api/v1/me/trip), so no event may be the only way to learn
 * something.
 *
 * <p>Kafka may bring an event twice. The version of the trip that was shown last is
 * remembered, and anything not newer is ignored.
 */
@Component
class TripPushes {

    /** After that the app has asked by itself, or the news would only confuse. */
    private static final Duration LATE = Duration.ofMinutes(2);
    private static final Duration REMEMBERED = Duration.ofMinutes(10);   // longer than LATE: an event that comes after that is not shown in any case

    private enum Result { DELIVERED, NOT_REACHED, FAILED, REPEATED, LATE }

    private final TripViews views;
    private final RidePins pins;
    private final GatewayClient gateway;
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final MeterRegistry meters;

    TripPushes(TripViews views, RidePins pins, GatewayClient gateway, StringRedisTemplate redis, JsonMapper json, MeterRegistry meters) {
        this.views = views;
        this.pins = pins;
        this.gateway = gateway;
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        for (Result result : Result.values()) {
            count(result);
        }
    }

    private record Event(UUID event_id, String type, UUID trip_id, Long version, long at_ms, UUID rider_id, UUID driver_id, UUID offered_driver_id,
                         Party cancelled_by, String reason, Long fare, String currency) {
        boolean valid() {
            return event_id != null && type != null && trip_id != null && version != null && at_ms > 0 && rider_id != null;
        }
    }

    @KafkaListener(id = "trip-push", topics = Trips.TOPIC, containerFactory = DeadLetters.FACTORY, concurrency = "4",
            properties = "auto.offset.reset=earliest")
    void read(String record) {
        Event event = parse(record);
        if (event.at_ms() < System.currentTimeMillis() - LATE.toMillis()) {
            count(Result.LATE).increment();
            return;
        }
        String key = "trip:pushed:" + event.trip_id();
        String shown = redis.opsForValue().get(key);
        if (shown != null && Long.parseLong(shown) >= event.version()) {
            count(Result.REPEATED).increment();
            return;
        }
        PushTripEventRequest.Builder push = PushTripEventRequest.newBuilder()
                .setEventId(event.event_id().toString()).setTripId(event.trip_id().toString());
        for (UUID user : describe(event, push)) {
            push.setTargetUserId(user.toString());
            Delivery delivery = gateway.event(push.build());
            if (delivery == Delivery.FAILED) {
                delivery = gateway.event(push.build());   // a slow moment of the gateway; the app ignores an event_id it has seen
            }
            count(Result.valueOf(delivery.name())).increment();
        }
        redis.opsForValue().set(key, event.version().toString(), REMEMBERED);
    }

    private Event parse(String record) {
        try {
            Event event = record == null ? null : json.readValue(record, Event.class);
            if (event != null && event.valid()) {
                return event;
            }
        } catch (JacksonException e) {
            // the same as an incomplete one; the message of the exception would repeat the content
        }
        throw new NeverWorks("not a trip event");
    }

    /** Fills in what the app shows. @return who is told */
    private Set<UUID> describe(Event event, PushTripEventRequest.Builder push) {
        switch (event.type()) {
            case "DriverAssigned" -> {
                Optional<Pickup> pickup = views.pickup(event.trip_id());
                if (pickup.isEmpty()) {
                    return Set.of();   // it has ended meanwhile; the next event says so
                }
                DriverCard driver = views.driver(event.driver_id());
                push.setDriverAssigned(DriverAssigned.newBuilder().setDriverId(driver.driverId().toString()).setDriverName(driver.name())
                        .setVehiclePlate(driver.vehiclePlate()).setVehicleModel(driver.vehicleModel())
                        .setPickupEtaSeconds(pickup.get().pickupEtaSeconds())
                        .setRidePin(pins.pin(event.trip_id(), pickup.get().pinVersion())));
                return Set.of(event.rider_id());
            }
            case "DriverArrived" -> {
                push.setDriverArrived(DriverArrived.newBuilder().setArrivedAt(GatewayClient.time(event.at_ms())));
                return Set.of(event.rider_id());
            }
            case "TripStarted" -> {
                push.setTripStarted(TripStarted.newBuilder().setStartedAt(GatewayClient.time(event.at_ms())));
                return Set.of(event.rider_id());
            }
            case "TripCompleted" -> {
                push.setTripCompleted(TripCompleted.newBuilder().setFinalFareMinorUnits(event.fare()).setCurrency(event.currency()));
                return Set.of(event.rider_id());
            }
            case "TripCancelled" -> {
                push.setTripCancelled(TripCancelled.newBuilder().setReason(event.reason())
                        .setCancelledBy(CancelledBy.valueOf("CANCELLED_BY_" + event.cancelled_by()))
                        .setFeeMinorUnits(event.fare() == null ? 0 : event.fare()).setCurrency(event.currency() == null ? "" : event.currency()));
                Set<UUID> told = new LinkedHashSet<>();
                if (event.cancelled_by() != Party.RIDER) {
                    told.add(event.rider_id());
                }
                if (event.cancelled_by() != Party.DRIVER && event.driver_id() != null) {
                    told.add(event.driver_id());
                }
                if (event.offered_driver_id() != null) {
                    told.add(event.offered_driver_id());   // takes the offer off the screen
                }
                return told;
            }
            default -> {
                return Set.of();   // TripRequested, or an event of a newer version of this app
            }
        }
    }

    private Counter count(Result result) {
        return Counter.builder("trip.pushes").description("Changes of trips shown on phones")
                .tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }
}
