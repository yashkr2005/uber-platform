package com.uber.safety;

import com.uber.routing.GeoPoint;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class WayTest {

    private static final double LAT = 12.97;
    private static final double LNG = 77.59;

    /** Metres to the east and to the north of a corner. */
    private static GeoPoint at(double east, double north) {
        return new GeoPoint(LAT + north / 111_195, LNG + east / (111_195 * Math.cos(Math.toRadians(LAT))));
    }

    @Test
    void howFarFromTheLineAndHowMuchIsLeft() {
        Way way = new Way(List.of(at(0, 0), at(1000, 0), at(1000, 500)));
        assertThat(way.length()).isCloseTo(1500, within(0.5));
        Way.Place place = way.place(at(400, 70), 1500);
        assertThat(place.off()).isCloseTo(70, within(0.5));
        assertThat(place.remaining()).isCloseTo(1100, within(0.5));
        place = way.place(at(1040, 200), 500);
        assertThat(place.off()).isCloseTo(40, within(0.5));
        assertThat(place.remaining()).isCloseTo(300, within(0.5));
        assertThat(way.place(at(-300, 0), 1500).off()).as("before its beginning: the distance to the end of the line, not to the line made longer")
                .isCloseTo(300, within(0.5));
    }

    /** Out and back in the same street: which of the two it is, is decided by where the car was before. */
    @Test
    void theSameStreetTwice() {
        Way way = new Way(List.of(at(0, 0), at(1000, 0), at(1000, 10), at(0, 10)));
        assertThat(way.place(at(300, 5), 1750).remaining()).as("on the way out").isCloseTo(1710, within(1.0));
        assertThat(way.place(at(300, 5), 400).remaining()).as("on the way back").isCloseTo(300, within(1.0));
    }

    @Test
    void aWayOfNoLength() {
        Way way = new Way(List.of(at(0, 0)));
        assertThat(way.length()).isZero();
        assertThat(way.place(at(30, 40), 0)).satisfies(p -> {
            assertThat(p.off()).isCloseTo(50, within(0.1));
            assertThat(p.remaining()).isZero();
        });
        assertThat(new Way(List.of(at(0, 0), at(0, 0))).place(at(0, 20), 0).off()).as("the same point twice").isCloseTo(20, within(0.1));
    }
}
