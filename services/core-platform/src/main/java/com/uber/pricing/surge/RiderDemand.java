package com.uber.pricing.surge;

import com.uber.pricing.surge.Sightings.Who;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Notes which riders asked for a price and where. In memory first, then to Redis
 * every 5 seconds in one go: a rider never waits for this, also not when Redis is
 * slow. If the pod dies, 5 seconds of demand are missing, which nobody notices.
 */
@Component
public class RiderDemand {

    private static final Logger log = LoggerFactory.getLogger(RiderDemand.class);
    /** Riders per city between two writes; far more than one pod can serve. */
    private static final int MAX_WAITING = 50_000;

    private final Sightings sightings;
    private Map<String, Map<String, String>> waiting = new HashMap<>();   // city -> rider -> hexagon

    public RiderDemand(Sightings sightings) {
        this.sightings = sightings;
    }

    public synchronized void add(String cityId, UUID riderId, String cell) {
        Map<String, String> riders = waiting.computeIfAbsent(cityId, c -> new HashMap<>());
        if (riders.size() < MAX_WAITING) {
            riders.put(riderId.toString(), cell);
        }
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void write() {
        Map<String, Map<String, String>> taken;
        synchronized (this) {
            taken = waiting;
            waiting = new HashMap<>();
        }
        long minute = Sightings.minute(System.currentTimeMillis());
        try {
            taken.forEach((cityId, riders) -> sightings.add(Who.RIDERS, cityId, minute, riders));
        } catch (DataAccessException e) {
            // Not kept for later: by then these riders have a price already.
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("surge_demand_not_stored");
        }
    }
}
