package com.uber.pricing.surge;

import com.uber.pricing.PricingProperties;
import com.uber.pricing.PricingProperties.SurgeSettings;
import com.uber.routing.Hexagons;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class SurgeCalculatorTest {

    private static final String STADIUM = "8860145b49fffff";
    private static final int GAP = 30;
    private static final int STEP = 20;

    private final Hexagons hexagons = new Hexagons();
    /** The settings of application.yml. */
    private final SurgeCalculator calculator = calculator(STEP);
    /** Without the limit per round: shows at once where the prices are heading. */
    private final SurgeCalculator unhurried = calculator(100);

    private SurgeCalculator calculator(int maxStep) {
        return new SurgeCalculator(hexagons, new PricingProperties(null, new SurgeSettings(8, 1.5, 25, 200, maxStep, GAP, 70), null));
    }

    @Test
    void enoughDriversMeanTheNormalPrice() {
        assertThat(calculator.calculate(Map.of(STADIUM, 30), Map.of(STADIUM, 30), Map.of())).isEmpty();
        assertThat(calculator.calculate(Map.of(), Map.of(), Map.of())).isEmpty();
        assertThat(calculator.calculate(Map.of(), Map.of(STADIUM, 30), Map.of())).isEmpty();
    }

    /** 20 riders, 4 free drivers: 20/5 = 4 riders each, 2.5 above normal -> +60% (62.5 rounded to tens). */
    @Test
    void moreRidersThanDriversRaiseThePrice() {
        assertThat(unhurried.calculate(Map.of(STADIUM, 20), Map.of(STADIUM, 4), Map.of())).containsEntry(STADIUM, 160);
        assertThat(unhurried.calculate(Map.of(STADIUM, 9), Map.of(STADIUM, 4), Map.of())).as("1.8 each").containsEntry(STADIUM, 110);
    }

    @Test
    void neverMoreThanTwice() {
        Map<String, Integer> surge = Map.of();
        for (int round = 0; round < 4; round++) {   // the first ones are held back by the step limit too
            surge = unhurried.calculate(Map.of(STADIUM, 40_000), Map.of(), surge);
        }
        assertThat(surge.values()).allMatch(p -> p <= 200).contains(200);
    }

    /** One rider with many accounts, or a family with their phones out, moves nothing. */
    @Test
    void aFewRidersChangeNothingEvenWithoutAnyDriver() {
        assertThat(unhurried.calculate(Map.of(STADIUM, 7), Map.of(), Map.of())).isEmpty();
        assertThat(unhurried.calculate(Map.of(STADIUM, 8), Map.of(), Map.of())).isNotEmpty();
    }

    /** A driver one street further is still a driver. */
    @Test
    void driversInTheNeighbourhoodCount() {
        Map<String, Integer> around = new HashMap<>();
        hexagons.rings(STADIUM, 1).get(1).forEach(cell -> around.put(cell, 5));   // 30 drivers x 0.4 = 12
        int alone = unhurried.calculate(Map.of(STADIUM, 40), Map.of(), Map.of()).get(STADIUM);
        int helped = unhurried.calculate(Map.of(STADIUM, 40), around, Map.of()).get(STADIUM);
        assertThat(alone).isEqualTo(200);
        assertThat(helped).as("40/13 = 3.1 riders each").isEqualTo(140);
    }

    /** From one round to the next nobody's price jumps, neither up nor down. */
    @Test
    void thePriceMovesInSmallSteps() {
        Map<String, Integer> rush = Map.of(STADIUM, 500);
        Map<String, Integer> now = Map.of();
        for (int expected : new int[]{120, 140, 160, 180, 200, 200}) {
            now = calculator.calculate(rush, Map.of(), now);
            assertThat(now).containsEntry(STADIUM, expected);
        }
        for (int expected : new int[]{180, 160, 140, 120}) {
            now = calculator.calculate(Map.of(), Map.of(), now);
            assertThat(now).containsEntry(STADIUM, expected);
        }
        assertThat(calculator.calculate(Map.of(), Map.of(), now)).as("back to normal").isEmpty();
    }

    /** For random cities, over several rounds: crossing a street never changes the price by more than the gap. */
    @Test
    void thereAreNoCliffs() {
        Random random = new Random(18);
        List<String> city = hexagons.rings(STADIUM, 9).stream().flatMap(List::stream).toList();
        int seen = 0;
        for (int round = 0; round < 40; round++) {
            Map<String, Integer> surge = Map.of();
            for (int i = 0; i < 6; i++) {
                Map<String, Integer> riders = new HashMap<>();
                Map<String, Integer> drivers = new HashMap<>();
                for (int k = 0; k < 12; k++) {
                    riders.put(city.get(random.nextInt(city.size())), random.nextInt(80));
                    drivers.put(city.get(random.nextInt(city.size())), random.nextInt(20));
                }
                Map<String, Integer> before = surge;
                surge = calculator.calculate(riders, drivers, before);
                for (String cell : hexagons.rings(STADIUM, 14).stream().flatMap(List::stream).toList()) {
                    int here = surge.getOrDefault(cell, 100);
                    assertThat(here).isBetween(100, 200);
                    assertThat(Math.abs(here - before.getOrDefault(cell, 100))).isLessThanOrEqualTo(STEP);
                    for (String neighbour : hexagons.rings(cell, 1).get(1)) {
                        assertThat(Math.abs(here - surge.getOrDefault(neighbour, 100))).isLessThanOrEqualTo(GAP);
                    }
                    seen = Math.max(seen, here);
                }
            }
        }
        assertThat(seen).as("the test did see high prices").isGreaterThan(150);
    }
}
