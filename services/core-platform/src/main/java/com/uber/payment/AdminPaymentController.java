package com.uber.payment;

import com.uber.admin.AuditLog;
import com.uber.common.web.ApiException;
import com.uber.payment.Payments.Refund;
import com.uber.payment.Reconciliation.Difference;
import com.uber.payment.Reconciliation.Report;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Payments for support: look, give money back, and see what the nightly comparison has found. */
@RestController
public class AdminPaymentController {

    private static final int DIFFERENCES = 200;

    private final Payments payments;
    private final Reconciliation reconciliation;
    private final AuditLog audit;

    public AdminPaymentController(Payments payments, Reconciliation reconciliation, AuditLog audit) {
        this.payments = payments;
        this.reconciliation = reconciliation;
        this.audit = audit;
    }

    /** @param tax platformFee driverShare: the parts of the amount */
    public record PaymentView(UUID tripId, UUID paymentId, String kind, String status, String failure, long amount, long tax, long platformFee,
                              long driverShare, long refunded, String currency, UUID riderId, UUID driverId, Instant createdAt, Instant paidAt) {
    }

    @GetMapping("/api/v1/admin/trips/{id}/payment")
    public PaymentView payment(@PathVariable UUID id) {
        Payment p = payments.find(id).orElseThrow(Payments::notFound);
        return new PaymentView(p.tripId(), p.paymentId(), p.kind().name(), p.status().name(), p.failureCode(), p.amount(), p.tax(), p.platformFee(),
                p.driverShare(), p.refunded(), p.currency(), p.riderId(), p.driverId(), p.createdAt(), p.paidAt());
    }

    /**
     * @param amount          left out: everything that is left
     * @param alreadyRefunded what the admin has in front of them. If somebody else was faster, it is not refunded twice
     * @param driverPays      the driver gives back their share, because it was their fault
     */
    public record RefundRequest(@Positive Long amount, @NotNull @PositiveOrZero Long alreadyRefunded, boolean driverPays,
                                @NotBlank @Size(max = 500) @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters") String note) {
    }

    /** Who does it and why goes into the audit log, in the same transaction. */
    @PostMapping("/api/v1/admin/trips/{id}/refund")
    public Refund refund(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody RefundRequest request) {
        return payments.refund(id, request.amount(), request.driverPays(), request.alreadyRefunded(), refund -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("amount", refund.amount());
            details.put("currency", refund.currency());
            details.put("waived", refund.waived());
            details.put("driver_pays", request.driverPays());
            details.put("note", request.note().strip());
            audit.record(UUID.fromString(token.getSubject()), "PAYMENT_REFUNDED", "TRIP", id, details);
        });
    }

    /** @param list the first 200 */
    public record ReconciliationView(Report report, List<Difference> list) {
    }

    /** @throws ApiException 404 if nobody has compared this day */
    @GetMapping("/api/v1/admin/reconciliations/{day}")
    public ReconciliationView reconciliation(@PathVariable LocalDate day) {
        Report report = reconciliation.report(day).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_RECONCILED", "This day has not been compared"));
        return new ReconciliationView(report, reconciliation.differences(day, DIFFERENCES));
    }
}
