package com.uber.routing;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HexagonsTest {

    private final Hexagons hexagons = new Hexagons();

    /** location-gateway names the hexagon of a driver, core-platform that of a rider. The Go test reads the same file. */
    @Test
    void javaAndGoNameTheSameHexagons() throws IOException {
        List<String[]> points = Files.readAllLines(Path.of("../../api/testdata/hexagons.csv")).stream()
                .filter(line -> !line.startsWith("#")).map(line -> line.split(",")).toList();
        assertThat(points).hasSizeGreaterThan(50);
        assertThat(points).allSatisfy(p ->
                assertThat(hexagons.cellAt(new GeoPoint(Double.parseDouble(p[0]), Double.parseDouble(p[1])))).isEqualTo(p[2]));
    }

    @Test
    void ringsGrowBySixHexagonsEach() {
        List<List<String>> rings = hexagons.rings("8860145b49fffff", 2);
        assertThat(rings).extracting(List::size).containsExactly(1, 6, 12);
        assertThat(rings.getFirst()).containsExactly("8860145b49fffff");
    }
}
