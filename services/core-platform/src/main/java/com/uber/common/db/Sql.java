package com.uber.common.db;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.UUID;
import java.util.stream.Collectors;

/** Java values in the form the PostgreSQL driver takes as a parameter. */
public final class Sql {

    private Sql() {
    }

    /**
     * For {@code = ANY(CAST(:ids AS uuid[]))}. One parameter however many IDs there
     * are; {@code IN (:ids)} would be another statement for every length of the list,
     * and each of them would be planned and remembered.
     */
    public static String array(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }

    public static OffsetDateTime time(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
