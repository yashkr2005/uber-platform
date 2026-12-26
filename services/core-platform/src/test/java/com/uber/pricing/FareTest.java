package com.uber.pricing;

import com.uber.routing.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class FareTest {

    private static final Fare MINI = new Fare(3000, 1200, 150, 5000);

    /** Worked out by hand, in paise. */
    @ParameterizedTest
    @CsvSource({
            "34416, 2207, 100, 1, 49817",      // 3000 + 34.416 x 1200 + 36.783 x 150 = 49816.7
            "34416, 2207, 100, 100, 49800",    // to whole rupees
            "34416, 2207, 140, 1, 69743",      // surge on the exact sum, rounded once
            "34416, 2207, 200, 1, 99633",
            "0, 0, 100, 1, 5000",              // the minimum
            "1000, 60, 100, 1, 5000",          // 4350: below it
            "1000, 60, 200, 1, 8700",
            "2000, 120, 100, 1, 5700",
            "1, 0, 200, 1, 6002",              // 3001.2 x 2
    })
    void theFareOfATrip(long meters, long seconds, int surge, long rounding, long expected) {
        assertThat(MINI.amount(new Route(meters, seconds, false), surge, rounding)).isEqualTo(expected);
    }

    /** Against exact decimal arithmetic, for trips of any length. */
    @Test
    void neverAPaisaOff() {
        Random random = new Random(18);
        for (int i = 0; i < 20_000; i++) {
            Fare fare = new Fare(random.nextInt(20_000), random.nextInt(5_000), random.nextInt(1_000), 1 + random.nextInt(10_000));
            long meters = random.nextInt(300_000);
            long seconds = random.nextInt(40_000);
            int surge = 100 + 10 * random.nextInt(11);
            BigDecimal sixtyTimes = BigDecimal.valueOf(fare.base() * 60)
                    .add(BigDecimal.valueOf(meters, 3).multiply(BigDecimal.valueOf(fare.perKm() * 60)))
                    .add(BigDecimal.valueOf(seconds * fare.perMinute()))
                    .multiply(BigDecimal.valueOf(surge, 2));
            BigDecimal exact = sixtyTimes.divide(BigDecimal.valueOf(60), 0, RoundingMode.HALF_UP);   // the only rounding
            assertThat(fare.amount(new Route(meters, seconds, false), surge, 1)).isEqualTo(Math.max(exact.longValueExact(), fare.minimum()));
        }
    }

    @Test
    void theLongestTripAndTheHighestPricesDoNotOverflow() {
        Fare highest = new Fare(1_000_000, 1_000_000, 1_000_000, 1);
        assertThat(highest.amount(new Route(200_000, 36_000, false), 200, 1)).isEqualTo(1_602_000_000L);
    }
}
