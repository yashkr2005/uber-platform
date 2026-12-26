package com.uber.dispatch;

import com.uber.common.db.Sql;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import com.uber.routing.Hexagons;
import com.uber.routing.Routes;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Finds the free drivers who can be at the pickup first.
 *
 * <ol>
 *   <li>Redis: who is in the hexagon of the pickup or around it, has sent a position in
 *       the last 30 s, drives the right kind of car, is free and has no offer open.</li>
 *   <li>Postgres: which of the nearest are really free and approved. Redis holds copies,
 *       and a copy can be a moment old.</li>
 *   <li>The map: how long each needs on the roads. The nearest in a straight line may be
 *       on the other side of a railway or drive away on a motorway.</li>
 * </ol>
 */
@Component
class DriverSearch {

    /**
     * All hexagons in one step: a driver who crosses a border between two separate
     * reads would be found twice or not at all. Rings that are not needed are not read.
     *
     * <pre>
     *   KEYS  the hexagons, inner rings first
     *   ARGV  1 city   2 kind of car   3 enough drivers   4 number of steps n
     *         5 ... 4+n: how many hexagons belong to the steps up to this one
     *         5+n ...: drivers who have been asked already
     * </pre>
     * Returns driver, lat, lng, driver, lat, lng, ...
     */
    private static final RedisScript<List> NEARBY = RedisScript.of("""
            local time = redis.call('TIME')
            local now = string.format('(%.0f', time[1] * 1000 + math.floor(time[2] / 1000))
            local city, tier, enough, steps = ARGV[1], ARGV[2], tonumber(ARGV[3]), tonumber(ARGV[4])
            local asked = {}
            for i = 5 + steps, #ARGV do
              asked[ARGV[i]] = true
            end
            local found, first = {}, 1
            for step = 1, steps do
              local last = tonumber(ARGV[4 + step])
              for i = first, last do
                for _, id in ipairs(redis.call('ZRANGEBYSCORE', KEYS[i], now, '+inf')) do
                  if not asked[id] and redis.call('GET', 'driver:online:{' .. city .. '}:' .. id) == tier
                      and redis.call('EXISTS', 'driver:lock:{' .. city .. '}:' .. id) == 0 then
                    local at = redis.call('HMGET', 'driver:loc:{' .. city .. '}:' .. id, 'lat', 'lng')
                    if at[1] and at[2] then
                      found[#found + 1], found[#found + 2], found[#found + 3] = id, at[1], at[2]
                    end
                  end
                end
              end
              if #found >= enough * 3 then
                break
              end
              first = last + 1
            end
            return found
            """, List.class);

    private final DispatchProperties properties;
    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final Hexagons hexagons;
    private final Routes routes;

    DriverSearch(DispatchProperties properties, StringRedisTemplate redis, JdbcClient jdbc, Hexagons hexagons, Routes routes) {
        this.properties = properties;
        this.redis = redis;
        this.jdbc = jdbc;
        this.hexagons = hexagons;
        this.routes = routes;
    }

    /** @param etaSeconds driving time to the pickup */
    record Candidate(UUID driverId, int etaSeconds) {
    }

    private record Nearby(UUID driverId, GeoPoint at, double meters) {
    }

    /** The best first; empty when nobody is free around the pickup. */
    List<Candidate> find(String cityId, VehicleTier tier, GeoPoint pickup, Collection<UUID> asked) {
        // Twice as many as are compared in the end: some of them turn out not to be free.
        List<Nearby> nearest = nearby(cityId, tier, pickup, asked).stream()
                .sorted(Comparator.comparingDouble(Nearby::meters)).limit(properties.candidates() * 2L).toList();
        if (nearest.isEmpty()) {
            return List.of();
        }
        Set<UUID> free = free(nearest.stream().map(Nearby::driverId).toList());
        List<Nearby> best = nearest.stream().filter(d -> free.contains(d.driverId())).limit(properties.candidates()).toList();
        List<Long> seconds = routes.durationsTo(pickup, best.stream().map(Nearby::at).toList());
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < best.size(); i++) {
            if (seconds.get(i) != null) {
                candidates.add(new Candidate(best.get(i).driverId(), Math.toIntExact(seconds.get(i))));
            }
        }
        candidates.sort(Comparator.comparingInt(Candidate::etaSeconds));   // equal times: still the nearest first
        return candidates;
    }

    private List<Nearby> nearby(String cityId, VehicleTier tier, GeoPoint pickup, Collection<UUID> asked) {
        List<List<String>> rings = hexagons.rings(hexagons.cellAt(pickup), properties.rings().getLast());
        List<String> keys = new ArrayList<>();
        List<Integer> upTo = new ArrayList<>();
        for (int ring = 0; ring < rings.size(); ring++) {
            rings.get(ring).forEach(cell -> keys.add("h3:drivers:{" + cityId + "}:" + cell));
            if (properties.rings().contains(ring)) {
                upTo.add(keys.size());
            }
        }
        List<String> args = new ArrayList<>(List.of(cityId, tier.name(), Integer.toString(properties.candidates()), Integer.toString(upTo.size())));
        upTo.forEach(n -> args.add(n.toString()));
        asked.forEach(id -> args.add(id.toString()));
        List<?> flat = redis.execute(NEARBY, keys, args.toArray());

        Map<UUID, Nearby> found = new HashMap<>();
        for (int i = 0; i + 2 < flat.size(); i += 3) {
            GeoPoint at = new GeoPoint(Double.parseDouble((String) flat.get(i + 1)), Double.parseDouble((String) flat.get(i + 2)));
            UUID id = UUID.fromString((String) flat.get(i));
            found.put(id, new Nearby(id, at, Routes.meters(at, pickup)));
        }
        return List.copyOf(found.values());
    }

    private Set<UUID> free(List<UUID> ids) {
        return new HashSet<>(jdbc.sql("""
                        SELECT driver_id FROM drivers
                        WHERE driver_id = ANY(CAST(:ids AS uuid[])) AND current_status = 'AVAILABLE' AND kyc_status = 'APPROVED'""")
                .param("ids", Sql.array(ids)).query(UUID.class).list());
    }
}
