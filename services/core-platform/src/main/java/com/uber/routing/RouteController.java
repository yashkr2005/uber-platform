package com.uber.routing;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Distance and time of a trip before it is booked. */
@RestController
public class RouteController {

    private final Routes routes;

    public RouteController(Routes routes) {
        this.routes = routes;
    }

    /** For any logged-in user. The positions are in the query string, which no log line contains. */
    @GetMapping("/api/v1/routes")
    public Route route(@RequestParam double fromLat, @RequestParam double fromLng,
                       @RequestParam double toLat, @RequestParam double toLng) {
        return routes.between(new GeoPoint(fromLat, fromLng), new GeoPoint(toLat, toLng));
    }
}
