package com.uber.common.security;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jwt.JWTClaimsSet;
import com.uber.auth.AuthProperties;
import com.uber.auth.token.AccessTokens;
import com.uber.auth.token.Sessions;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The key that signs access tokens is changed while people are logged in (docs/KEYS.md). */
class SigningKeyChangeTest {

    private final TestKeys before = TestKeys.generate();
    private final TestKeys after = TestKeys.generate();
    private final UserEntity rider = mock(UserEntity.class);

    /** Signs with one key, and checks with all it knows. */
    private record Pod(AccessTokens tokens, JwtDecoder decoder) {
        String login(UserEntity user) {
            return tokens.issue(user).token();
        }
    }

    private static Pod pod(TestKeys inUse, TestKeys... others) {
        AuthProperties properties = AuthPropertiesFixture.whileChanging(inUse, Stream.of(others).map(TestKeys::signingKeyPkcs8).toList(), 1, List.of());
        AccessTokens tokens = new AccessTokens(properties);
        return new Pod(tokens, new SecurityConfig().jwtDecoder(tokens, properties, mock(Sessions.class)));
    }

    @BeforeEach
    void somebody() {
        when(rider.getId()).thenReturn(UUID.randomUUID());
        when(rider.getRole()).thenReturn(Role.RIDER);
        when(rider.getCityId()).thenReturn("BLR");
    }

    /** While pods restart one by one, those of two steps run side by side, and a request may reach any of them. */
    @Test
    void nobodyIsLoggedOutInAnyStep() {
        List<Pod> steps = List.of(pod(before), pod(before, after), pod(after, before), pod(after));
        for (int i = 0; i + 1 < steps.size(); i++) {
            Pod now = steps.get(i);
            Pod next = steps.get(i + 1);
            assertThat(now.decoder().decode(next.login(rider)).getSubject()).as("a pod of step %d gets a token of step %d", i, i + 1)
                    .isEqualTo(rider.getId().toString());
            if (i < 2) {   // the last step begins when the tokens of the old key have expired
                assertThat(next.decoder().decode(now.login(rider)).getSubject()).isEqualTo(rider.getId().toString());
            }
        }
        assertThatThrownBy(() -> steps.getLast().decoder().decode(steps.getFirst().login(rider)))
                .as("whoever has stolen the old key gets nothing for it").isInstanceOf(JwtException.class);
    }

    /** Envoy and the gateway look here before they see the first token of the new key. */
    @Test
    void theNewKeyIsPublishedBeforeItIsUsedAndNoPrivateHalfEver() {
        AccessTokens tokens = pod(before, after).tokens();
        assertThat(tokens.publicKeys().getKeys()).hasSize(2).noneMatch(JWK::isPrivate);
        assertThat(tokens.publicKeys().getKeys().getFirst().getKeyID()).isNotEqualTo(tokens.publicKeys().getKeys().getLast().getKeyID());
    }

    @Test
    void aKeyNobodyHasNamedSignsForNobody() {
        String forged = TestKeys.sign(before.stranger(), new JWTClaimsSet.Builder().issuer("uber-platform").audience("uber-apps")
                .subject(rider.getId().toString()).expirationTime(Date.from(Instant.now().plusSeconds(600))).build());
        for (Pod pod : List.of(pod(before), pod(before, after))) {
            assertThatThrownBy(() -> pod.decoder().decode(forged)).isInstanceOf(JwtException.class);
        }
    }
}
