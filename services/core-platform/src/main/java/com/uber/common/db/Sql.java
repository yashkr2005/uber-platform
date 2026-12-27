package com.uber.common.db;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.UUID;
import java.util.stream.Collectors;

/** Java values in the form the PostgreSQL driver takes as a parameter. */
public final class Sql {

    /**
     * A condition that is always true, and lets the statement end before its change is on the disk: Postgres writes it
     * there within half a second. On a busy disk the wait can be most of a request's time, and there were 25 per ride,
     * more than half for notes like "I am looking at this trip now".
     * <p>
     * Only a crash of Postgres in that half second loses the change; everybody sees it at once. So this is for changes
     * that are simply made again, each says why, and never for something a user was told: no booking, no step of a ride,
     * no money. It counts for the whole transaction, so the statement has to be alone in it. Every integration test
     * runs with a trigger that refuses it for the others (IntegrationTest).
     */
    public static final String WITHOUT_WAITING_FOR_THE_DISK = "(SELECT set_config('synchronous_commit', 'off', true)) = 'off'";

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
