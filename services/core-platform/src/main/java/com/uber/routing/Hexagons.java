package com.uber.routing;

import com.uber.h3core.H3Core;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * The map divided into hexagons (H3, resolution 8: about 0.74 km2 each), the same
 * ones location-gateway uses. A cell is its 15-character text, e.g. "8860145b49fffff".
 */
@Component
public class Hexagons {

    public static final int RESOLUTION = 8;

    private final H3Core h3;

    public Hexagons() {
        try {
            this.h3 = H3Core.newInstance();   // unpacks its native library into the temp folder
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String cellAt(GeoPoint point) {
        return h3.latLngToCellAddress(point.lat(), point.lng(), RESOLUTION);
    }

    /** The cell itself, its 6 neighbours, the 12 around those, ...: rings 0 to {@code distance}. */
    public List<List<String>> rings(String cell, int distance) {
        return h3.gridDiskDistances(cell, distance);
    }
}
