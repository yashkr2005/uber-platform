package com.uber.pricing.surge;

import com.uber.pricing.PricingProperties.SurgeSettings;
import com.uber.routing.Hexagons;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * From "who is where" to "what costs how much". Pure arithmetic: no Redis, no
 * clock. All prices in percent, 100 = normal, in steps of 10.
 *
 * <ol>
 *   <li><b>Count around each hexagon,</b> not only in it: neighbours count 40%,
 *       the ring behind them 10%. Riders and drivers cross a street without
 *       noticing that it is a border.</li>
 *   <li><b>Compare:</b> riders / (free drivers + 1). Up to {@code normalRidersPerDriver}
 *       the price is normal, each further rider per driver adds
 *       {@code percentPerRider}, up to {@code maxPercent}. The +1 keeps "no
 *       driver at all" finite. Fewer than {@code minRiders} riders change nothing.</li>
 *   <li><b>No cliffs:</b> two neighbouring hexagons differ by at most
 *       {@code maxNeighbourGap}. The surroundings of an expensive hexagon are
 *       raised, or everybody would walk across the street to order.</li>
 *   <li><b>Small steps:</b> nobody's price changes by more than {@code maxStep}
 *       from one round to the next, up or down.</li>
 * </ol>
 */
@Component
class SurgeCalculator {

    private static final double[] RING_WEIGHTS = {1.0, 0.4, 0.1};

    private final Hexagons hexagons;
    private final SurgeSettings settings;

    SurgeCalculator(Hexagons hexagons, com.uber.pricing.PricingProperties properties) {
        this.hexagons = hexagons;
        this.settings = properties.surge();
    }

    /**
     * @param riders   different riders who asked for a price, per hexagon
     * @param drivers  free drivers per hexagon
     * @param previous the result of the last round
     * @return hexagons above the normal price only
     */
    Map<String, Integer> calculate(Map<String, Integer> riders, Map<String, Integer> drivers, Map<String, Integer> previous) {
        Set<String> candidates = new HashSet<>();
        riders.keySet().forEach(cell -> hexagons.rings(cell, RING_WEIGHTS.length - 1).forEach(candidates::addAll));

        Map<String, Integer> target = new HashMap<>();
        for (String cell : candidates) {
            int percent = percent(cell, riders, drivers);
            if (percent > 100) {
                target.put(cell, percent);
            }
        }
        raiseNeighbours(target);
        return step(previous, target);
    }

    private int percent(String cell, Map<String, Integer> riders, Map<String, Integer> drivers) {
        List<List<String>> rings = hexagons.rings(cell, RING_WEIGHTS.length - 1);
        double asking = 0;
        double free = 0;
        for (int r = 0; r < rings.size(); r++) {
            for (String near : rings.get(r)) {
                asking += RING_WEIGHTS[r] * riders.getOrDefault(near, 0);
                free += RING_WEIGHTS[r] * drivers.getOrDefault(near, 0);
            }
        }
        if (asking < settings.minRiders()) {
            return 100;
        }
        double above = asking / (free + 1) - settings.normalRidersPerDriver();
        long percent = 100 + Math.round(Math.max(0, above) * settings.percentPerRider() / 10) * 10;
        return (int) Math.min(percent, settings.maxPercent());
    }

    /** From the most expensive hexagon outwards, each ring one gap cheaper. */
    private void raiseNeighbours(Map<String, Integer> percents) {
        record Entry(String cell, int percent) {
        }
        PriorityQueue<Entry> queue = new PriorityQueue<>((a, b) -> Integer.compare(b.percent(), a.percent()));
        percents.forEach((cell, percent) -> queue.add(new Entry(cell, percent)));
        while (!queue.isEmpty()) {
            Entry e = queue.poll();
            int least = e.percent() - settings.maxNeighbourGap();
            if (percents.get(e.cell()) != e.percent() || least <= 100) {
                continue;   // raised meanwhile, or nothing left to pass on
            }
            for (String neighbour : hexagons.rings(e.cell(), 1).get(1)) {
                if (percents.getOrDefault(neighbour, 100) < least) {
                    percents.put(neighbour, least);
                    queue.add(new Entry(neighbour, least));
                }
            }
        }
    }

    /** Limiting every hexagon to previous +/- step keeps rule 3: both sides of a border move within the same limits. */
    private Map<String, Integer> step(Map<String, Integer> previous, Map<String, Integer> target) {
        Set<String> cells = new HashSet<>(previous.keySet());
        cells.addAll(target.keySet());
        Map<String, Integer> next = new HashMap<>();
        for (String cell : cells) {
            int before = previous.getOrDefault(cell, 100);
            int percent = Math.clamp(target.getOrDefault(cell, 100), before - settings.maxStep(), before + settings.maxStep());
            if (percent > 100) {
                next.put(cell, percent);
            }
        }
        return next;
    }
}
