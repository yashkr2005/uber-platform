package com.uber.auth.token;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sealed copy of the new token that Redis keeps for the grace window: only
 * the previous token opens it, and nothing Redis holds does.
 */
class RefreshTokensTest {

    private final String session = UUID.randomUUID().toString();
    private final String previous = session + ".AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private final String next = session + ".BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    @Test
    void thePreviousTokenOpensTheSealedNewToken() {
        String sealed = RefreshTokens.seal(next, previous, session);

        assertThat(sealed).doesNotContain(next, next.substring(37));
        assertThat(RefreshTokens.open(sealed, previous, session)).hasValue(next);
    }

    @Test
    void theKeyIsNotTheHashThatRedisStores() {
        byte[] storedHash = HexFormat.of().parseHex(RefreshTokens.sha256(previous));

        assertThat(RefreshTokens.sealingKey(previous)).hasSize(32).isNotEqualTo(storedHash);
    }

    @Test
    void anyOtherTokenSessionOrChangedByteFailsToOpen() {
        String sealed = RefreshTokens.seal(next, previous, session);

        assertThat(RefreshTokens.open(sealed, next, session)).as("another token").isEmpty();
        assertThat(RefreshTokens.open(sealed, previous, UUID.randomUUID().toString())).as("another session").isEmpty();

        byte[] bytes = Base64.getUrlDecoder().decode(sealed);
        bytes[bytes.length - 1] ^= 1;
        String changed = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        assertThat(RefreshTokens.open(changed, previous, session)).as("one flipped bit").isEmpty();

        assertThat(RefreshTokens.open("not base64!", previous, session)).isEmpty();
        assertThat(RefreshTokens.open("", previous, session)).isEmpty();
    }

    @Test
    void sealingTheSameTokenTwiceGivesDifferentData() {
        assertThat(RefreshTokens.seal(next, previous, session)).as("fresh IV every time")
                .isNotEqualTo(RefreshTokens.seal(next, previous, session));
    }
}
