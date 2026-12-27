package com.uber.payment;

import com.uber.common.id.UuidV7;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.UUID;

/**
 * The books (tables ledger_transactions and ledger_entries of V2): every movement of
 * money once, as a debit in one account and a credit in another. Nothing is ever
 * changed or deleted there; what was wrong gets an entry of its own.
 *
 * <p>MANDATORY: the entry belongs to the transaction of the change it is about. A
 * payment that is marked as paid, with the entry lost, is what this prevents.
 */
@Component
class Ledger {

    enum Type { TRIP_CHARGE, CANCELLATION_FEE, PAYMENT_RECEIVED, TRIP_REFUND, REFUND_PAID }

    enum Account { RIDER, DRIVER, PLATFORM_REVENUE, TAX_PAYABLE, PAYMENT_GATEWAY_CLEARING }

    /** One side of an entry. owner: whose account it is, null for ours. An amount of 0 is left out. */
    record Leg(Account account, UUID owner, boolean debit, long amount) {
    }

    static Leg debit(Account account, UUID owner, long amount) {
        return new Leg(account, owner, true, amount);
    }

    static Leg credit(Account account, UUID owner, long amount) {
        return new Leg(account, owner, false, amount);
    }

    private final JdbcClient jdbc;

    Ledger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param key names this movement of money for ever: a second one with the same key is refused by the
     *            table. That would be a mistake of the caller, so it is an error and not ignored.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void post(String key, Type type, UUID tripId, String currency, Leg... legs) {
        UUID id = UuidV7.next();
        jdbc.sql("""
                        INSERT INTO ledger_transactions (transaction_id, idempotency_key, transaction_type, trip_id, currency)
                        VALUES (:id, :key, :type, :trip, :currency)""")
                .param("id", id).param("key", key).param("type", type.name()).param("trip", tripId).param("currency", currency)
                .update();
        for (Leg leg : Arrays.stream(legs).filter(l -> l.amount() != 0).toList()) {
            jdbc.sql("""
                            INSERT INTO ledger_entries (entry_id, transaction_id, account_type, account_owner_id, direction, amount_minor_units, currency)
                            VALUES (:entry, :id, :account, :owner, :direction, :amount, :currency)""")
                    .param("entry", UuidV7.next()).param("id", id).param("account", leg.account().name()).param("owner", leg.owner())
                    .param("direction", leg.debit() ? "DEBIT" : "CREDIT").param("amount", leg.amount()).param("currency", currency)
                    .update();
        }
    }
}
