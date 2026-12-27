package com.uber.payment;

import com.uber.common.kafka.DeadLetters;
import com.uber.common.kafka.DeadLetters.NeverWorks;
import com.uber.trip.Trips;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

/**
 * Starts the payment when a trip is over, by reading the topic trip.events. The driver's
 * "Complete" does not wait for it: with the payment provider down, rides still end, and
 * they are paid when it is back.
 *
 * <p>The amount is the one in the event, saved together with the end of the trip. Nothing
 * is calculated again here, so an event that is read a second time, a week later and with
 * new prices, says the same.
 */
@Component
class TripCharges {

    private final Payments payments;
    private final JsonMapper json;

    TripCharges(Payments payments, JsonMapper json) {
        this.payments = payments;
        this.json = json;
    }

    private record Event(String type, UUID trip_id, UUID rider_id, UUID driver_id, Long fare, String currency) {
    }

    @KafkaListener(id = "payments", topics = Trips.TOPIC, containerFactory = DeadLetters.FACTORY, concurrency = "4",
            properties = "auto.offset.reset=earliest")
    void read(String record) {
        Event event = parse(record);
        boolean completed = event.type().equals("TripCompleted");
        if (!completed && !event.type().equals("TripCancelled") || !completed && event.fare() == null) {
            return;   // an earlier step of a trip, or cancelled without a fee
        }
        if (event.trip_id() == null || event.rider_id() == null || event.driver_id() == null || event.currency() == null
                || event.fare() == null || event.fare() < 0) {
            throw new NeverWorks("a finished trip without its price");   // to the dead letters, and an alert
        }
        if (event.fare() > 0) {
            payments.open(event.trip_id(), completed ? Payment.Kind.FARE : Payment.Kind.CANCELLATION_FEE,
                    event.rider_id(), event.driver_id(), event.fare(), event.currency());
        }
    }

    private Event parse(String record) {
        try {
            Event event = record == null ? null : json.readValue(record, Event.class);
            if (event != null && event.type() != null) {
                return event;
            }
        } catch (JacksonException e) {
            // the same as an incomplete one; the message of the exception would repeat the content
        }
        throw new NeverWorks("not a trip event");
    }
}
