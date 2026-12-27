package com.uber.payment;

import org.junit.jupiter.api.Test;

import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

class SplitTest {

    @Test
    void theTaxIsInsideThePrice() {
        assertThat(Split.of(10_500, 5, 20)).isEqualTo(new Split(500, 2_000, 8_000));
        assertThat(Split.of(10_500, 0, 0)).isEqualTo(new Split(0, 0, 10_500));
        assertThat(Split.of(1, 5, 20)).isEqualTo(new Split(0, 0, 1));
    }

    /** Whatever the price, the parts are the whole, and whatever is refunded in how many steps, all of it is what was paid. */
    @Test
    void nothingIsLostByRounding() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        for (int i = 0; i < 20_000; i++) {
            long amount = random.nextLong(1, i % 2 == 0 ? 200 : 1_000_000_000);
            Split all = Split.of(amount, random.nextInt(0, 41), random.nextInt(0, 51));
            assertThat(all.amount()).isEqualTo(amount);
            assertThat(Math.min(all.tax(), Math.min(all.platformFee(), all.driverShare()))).isNotNegative();
            long tax = 0, fee = 0, driver = 0, refunded = 0;
            while (refunded < amount) {
                long now = random.nextBoolean() ? 1 : random.nextLong(1, amount - refunded + 1);
                if (amount - refunded > 50 && random.nextInt(20) == 0) {
                    now = amount - refunded;
                }
                Split back = all.ofRefund(refunded, now);
                assertThat(back.amount()).isEqualTo(now);
                assertThat(Math.min(back.tax(), Math.min(back.platformFee(), back.driverShare()))).as("nobody gets a bill for a refund").isNotNegative();
                tax += back.tax();
                fee += back.platformFee();
                driver += back.driverShare();
                refunded += now;
            }
            assertThat(new Split(tax, fee, driver)).isEqualTo(all);
        }
    }
}
