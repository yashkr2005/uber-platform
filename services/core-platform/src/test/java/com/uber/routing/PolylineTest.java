package com.uber.routing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** The format in which the map service sends a line. */
class PolylineTest {

    /** The other direction, only for this test. */
    private static String write(List<GeoPoint> points) {
        StringBuilder out = new StringBuilder();
        long[] last = new long[2];
        for (GeoPoint p : points) {
            long[] now = {Math.round(p.lat() * 1e6), Math.round(p.lng() * 1e6)};
            for (int axis = 0; axis < 2; axis++) {
                long difference = now[axis] - last[axis];
                long bits = difference < 0 ? ~(difference << 1) : difference << 1;
                while (bits >= 32) {
                    out.append((char) ((bits & 31 | 32) + 63));
                    bits >>= 5;
                }
                out.append((char) (bits + 63));
            }
            last = now;
        }
        return out.toString();
    }

    /** The example of Google's description of the format, which has 5 decimals instead of 6. */
    @Test
    void theExampleOfTheDescription() {
        assertThat(OsrmClient.points("_p~iF~ps|U_ulLnnqC_mqNvxq`@"))
                .containsExactly(new GeoPoint(3.85, -12.02), new GeoPoint(4.07, -12.095), new GeoPoint(4.3252, -12.6453));
    }

    @Test
    void whatWasWrittenIsRead() {
        Random random = new Random(23);
        for (int i = 0; i < 200; i++) {
            List<GeoPoint> points = new ArrayList<>();
            for (int n = random.nextInt(1, 50); n > 0; n--) {
                points.add(new GeoPoint(random.nextInt(-90_000_000, 90_000_001) / 1e6, random.nextInt(-180_000_000, 180_000_001) / 1e6));
            }
            assertThat(OsrmClient.points(write(points))).isEqualTo(points);
        }
        assertThat(OsrmClient.points("")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"_p~iF", "_p~iF~ps|", "_p~iF~ps|U_", "hello world", "~~~~~~~~~~~~~~~~~~~~", "\u0000\u0000", "ü?", "_c`|@????", "????_____"})
    void nonsenseIsNoLine(String nonsense) {
        assertThat(OsrmClient.points(nonsense)).isEmpty();
    }
}
