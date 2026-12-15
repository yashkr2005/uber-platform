package com.uber.common.id;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UuidV7Test {

    @Test
    void isVersion7WithTheRfcVariantAndTheCurrentTime() {
        Instant before = Instant.now();
        UUID id = UuidV7.next();

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
        assertThat(Duration.between(before, UuidV7.timestamp(id)).abs()).isLessThan(Duration.ofSeconds(1));
    }

    @Test
    void idsAreUniqueAndLaterOnesSortLaterAcrossMilliseconds() throws InterruptedException {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            ids.add(UuidV7.next());
        }
        assertThat(ids).hasSize(100_000);

        UUID early = UuidV7.next();
        Thread.sleep(2);
        UUID late = UuidV7.next();
        // Same order as PostgreSQL's uuid comparison: the timestamp comes first.
        assertThat(early.toString()).isLessThan(late.toString());
    }

    @Test
    void lowerBoundSortsAtOrBeforeEveryIdOfThatMoment() throws InterruptedException {
        Instant moment = Instant.now();
        Thread.sleep(1);
        UUID bound = UuidV7.lowerBound(moment);

        assertThat(bound.toString()).isLessThanOrEqualTo(UuidV7.next().toString());
        assertThat(UuidV7.timestamp(bound)).isEqualTo(Instant.ofEpochMilli(moment.toEpochMilli()));
    }

    @Test
    void timestampRefusesOtherVersions() {
        assertThatThrownBy(() -> UuidV7.timestamp(UUID.randomUUID())).isInstanceOf(IllegalArgumentException.class);
    }
}
