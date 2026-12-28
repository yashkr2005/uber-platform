package com.uber.payment;

import com.uber.common.id.UuidV7;
import com.uber.payment.PaymentOrder.Kind;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentOrderTest {

    @Test
    void theSameOrderHasTheSameIdForEver() {
        UUID trip = UUID.fromString("019b64a0-1c2d-7abc-8def-0123456789ab");
        // Never change this: the provider knows the orders of all trips by these IDs.
        assertThat(PaymentOrder.id(trip, Kind.CHARGE, 1)).hasToString("019b64a0-1c2d-7001-98a1-3d463c2b8d20");
        assertThat(PaymentOrder.id(trip, Kind.CHARGE, 1)).isEqualTo(PaymentOrder.id(trip, Kind.CHARGE, 1));
        assertThat(PaymentOrder.id(trip, Kind.CHARGE, 1).version()).isEqualTo(7);
        assertThat(PaymentOrder.id(trip, Kind.CHARGE, 1).variant()).isEqualTo(2);
        assertThat(UuidV7.timestamp(PaymentOrder.id(trip, Kind.CHARGE, 1))).isEqualTo(UuidV7.timestamp(trip));
    }

    @Test
    void everyOtherOrderHasAnotherOne() {
        UUID trip = UuidV7.next();
        List<UUID> all = new ArrayList<>();
        for (int number = 1; number <= 30; number++) {
            for (Kind kind : Kind.values()) {
                all.add(PaymentOrder.id(trip, kind, number));
            }
        }
        Stream.generate(UuidV7::next).limit(100).forEach(other -> all.add(PaymentOrder.id(other, Kind.CHARGE, 1)));
        assertThat(all).doesNotHaveDuplicates();
        assertThat(PaymentOrder.id(trip, Kind.RETURN, 9).toString()).as("in the order in which they were made").isLessThan(PaymentOrder.id(trip, Kind.CHARGE, 10).toString());
        assertThatThrownBy(() -> PaymentOrder.id(trip, Kind.CHARGE, 4096)).isInstanceOf(IllegalArgumentException.class);
    }
}
