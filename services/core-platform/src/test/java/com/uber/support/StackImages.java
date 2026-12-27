package com.uber.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The images of infra/docker-compose.yml, so that tests always run against the versions the stack runs. */
public final class StackImages {

    private StackImages() {
    }

    /** @param name without the version, e.g. {@code redis} */
    public static String of(String name) {
        try {
            return Files.readAllLines(Path.of("../../infra/docker-compose.yml")).stream().map(String::trim)
                    .filter(line -> line.startsWith("image: " + name + ":")).map(line -> line.substring("image: ".length()).split("\\s", 2)[0])
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("no image " + name + " in docker-compose.yml"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
