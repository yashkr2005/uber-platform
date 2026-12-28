package com.uber.payment;

import com.uber.payment.Receipts.Day;
import com.uber.payment.Receipts.Receipt;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Money, as riders and drivers see it. Amounts are never in a request: they come from the trip. */
@RestController
public class PaymentController {

    private final Receipts receipts;
    private final Payments payments;

    public PaymentController(Receipts receipts, Payments payments) {
        this.receipts = receipts;
        this.payments = payments;
    }

    /** For the rider and the driver of this trip, each with their own side of it. */
    @GetMapping("/api/v1/trips/{id}/receipt")
    public Receipt receipt(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return receipts.of(id, id(token));
    }

    /** @param status PENDING: the provider is asked now, and the result comes to the phone, or with the receipt. PAID, WAIVED: there is nothing to pay */
    public record Paying(String status) {
    }

    /** Tries a declined payment again. 202: this call has started it. 200: nothing to do, also because an earlier tap has started it. */
    @PostMapping("/api/v1/trips/{id}/pay")
    public ResponseEntity<Paying> payAgain(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        Payment.Status found = payments.payAgain(id, id(token));
        return found == Payment.Status.FAILED ? ResponseEntity.accepted().body(new Paying(Payment.Status.PENDING.name()))
                : ResponseEntity.ok(new Paying(found.name()));
    }

    /** @param days newest first; days without a trip are left out */
    public record Earnings(LocalDate from, LocalDate to, List<Day> days) {
    }

    @GetMapping("/api/v1/driver/earnings")
    public Earnings earnings(@AuthenticationPrincipal Jwt token, @RequestParam LocalDate from, @RequestParam LocalDate to) {
        return new Earnings(from, to, receipts.earnings(id(token), from, to));
    }

    private static UUID id(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
