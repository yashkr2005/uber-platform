package com.uber.trip;

import com.uber.common.id.UuidV7;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RidePinsTest {

    private final RidePins pins = pins(new byte[32]);

    @Test
    void everyPodCalculatesTheSamePinAndTheCounterMakesANewOne() {
        UUID trip = UuidV7.next();
        assertThat(pins(new byte[32]).pin(trip, 1)).isEqualTo(pins.pin(trip, 1)).matches("[0-9]{4}");
        int same = 0;
        for (int i = 0; i < 1000; i++) {
            UUID t = UuidV7.next();
            same += pins.pin(t, 1).equals(pins.pin(t, 2)) ? 1 : 0;
            same += pins.pin(t, 1).equals(pins(key(7)).pin(t, 1)) ? 1 : 0;
        }
        assertThat(same).as("by chance, one in 10,000").isLessThan(5);
        assertThat(pins.matches(pins.pin(trip, 1), trip, 1)).isTrue();
        assertThat(pins.matches("", trip, 1)).isFalse();
    }

    /** No digit is likelier than another: whoever knows a favourite needs fewer tries. */
    @Test
    void allPinsAreEquallyLikely() {
        int[][] seen = new int[4][10];
        for (int i = 0; i < 20_000; i++) {
            String pin = pins.pin(UuidV7.next(), 1);
            for (int place = 0; place < 4; place++) {
                seen[place][pin.charAt(place) - '0']++;
            }
        }
        for (int[] place : seen) {
            assertThat(Arrays.stream(place).boxed().toList()).as("2,000 each, more or less").allMatch(n -> n > 1_780 && n < 2_220);   // five standard deviations
        }
    }

    @Test
    void theLanguageOfTheServerDoesNotChangeTheDigits() {
        Locale before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("ar-EG"));
        try {
            assertThat(pins.pin(UuidV7.next(), 1)).matches("[0-9]{4}");
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void aBadKeyStopsTheStartWithoutShowingIt() {
        for (String bad : new String[]{"not base64 secret!", Base64.getEncoder().encodeToString(new byte[31])}) {
            assertThatThrownBy(() -> new RidePins(new TripProperties(bad, Duration.ofMinutes(3), null)))
                    .hasMessageContaining("uber.trips.pin-key").hasMessageNotContaining(bad);
        }
        assertThat(new TripProperties("the key", Duration.ofMinutes(3), null).toString()).doesNotContain("the key");
    }

    private static byte[] key(int fill) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) fill);
        return key;
    }

    private static RidePins pins(byte[] key) {
        return new RidePins(new TripProperties(Base64.getEncoder().encodeToString(key), Duration.ofMinutes(3), null));
    }
}
