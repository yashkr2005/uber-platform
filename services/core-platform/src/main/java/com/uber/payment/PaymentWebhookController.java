package com.uber.payment;

import com.uber.common.web.ApiException;
import com.uber.payment.HttpPaymentProvider.OrderJson;
import com.uber.payment.WebhookSignature.Check;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * The payment provider tells us what became of an order. The address is public, so the
 * signature is the only door: without a valid one, not even the JSON is read.
 *
 * <p>The provider sends a message again until it gets a 200, sometimes also after one, and
 * not in order. Its event ID is a unique column: an event that was here before changes
 * nothing. And also without that nothing would count twice, see {@link Payments}.
 */
@RestController
class PaymentWebhookController {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);
    private static final int MAX_BYTES = 16 * 1024;

    private final Payments payments;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final WebhookSignature signature;
    private final MeterRegistry meters;

    PaymentWebhookController(Payments payments, JdbcClient jdbc, JsonMapper json, PaymentProperties properties, MeterRegistry meters) {
        this.payments = payments;
        this.jdbc = jdbc;
        this.json = json;
        this.signature = new WebhookSignature(properties.provider().webhookSecret(), properties.provider().webhookOtherSecrets());
        this.meters = meters;
        for (String result : new String[]{"accepted", "repeated", "forged", "too_old", "unreadable"}) {
            count(result);
        }
    }

    private record Event(String id, String type, OrderJson order) {
    }

    @PostMapping("/api/v1/webhooks/payments")
    ResponseEntity<Void> receive(@RequestHeader(name = "Payment-Signature", required = false) String header, HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        Check check = body.length > MAX_BYTES ? Check.FORGED : signature.check(header, body, Instant.now());
        if (check != Check.VALID) {
            count(check == Check.FORGED ? "forged" : "too_old").increment();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "The signature is missing, wrong or too old");
        }
        Event event = parse(body);
        PaymentProvider.OrderState state = event.order().state().orElseThrow(this::unreadable);
        // The result is saved in the same transaction. If that is rolled back, the event is new again when it is repeated.
        boolean[] saved = {false};   // of copies that come at the same moment, one is saved
        boolean isNew = jdbc.sql("SELECT NOT EXISTS (SELECT 1 FROM payment_webhooks WHERE event_id = :id)").param("id", event.id()).query(Boolean.class).single();
        if (isNew) {
            payments.settle(state, result -> saved[0] = jdbc.sql("""
                            INSERT INTO payment_webhooks (event_id, order_id, type, result) VALUES (:id, :order, :type, :result)
                            ON CONFLICT (event_id) DO NOTHING""")
                    .param("id", event.id()).param("order", state.orderId()).param("type", event.type()).param("result", result.name()).update() == 1);
        }
        count(saved[0] ? "accepted" : "repeated").increment();
        return ResponseEntity.ok().build();
    }

    private Event parse(byte[] body) {
        try {
            Event event = json.readValue(body, Event.class);
            if (event != null && event.order() != null && event.id() != null && event.id().matches("[A-Za-z0-9_-]{1,64}")
                    && event.type() != null && event.type().matches("[a-z._]{1,40}")) {
                return event;
            }
        } catch (JacksonException e) {
            // the same as an incomplete one
        }
        throw unreadable();
    }

    /** Signed, but not what we expect: the provider has changed something. Its repetitions keep the message until we understand it. */
    private ApiException unreadable() {
        count("unreadable").increment();
        log.atError().log("payment_webhook_unreadable");
        return new ApiException(HttpStatus.BAD_REQUEST, "UNREADABLE", "This is not an event we know");
    }

    @Scheduled(initialDelay = 20, fixedDelay = 24 * 60, timeUnit = TimeUnit.MINUTES)
    void deleteOld() {
        try {
            jdbc.sql("DELETE FROM payment_webhooks WHERE received_at < now() - interval '90 days'").update();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("payment_webhooks_not_cleaned");
        }
    }

    private Counter count(String result) {
        return Counter.builder("payments.webhooks").description("Messages of the payment provider").tag("result", result).register(meters);
    }
}
