package com.uber.auth;

import com.uber.auth.otp.SmsConfig;
import com.uber.auth.risk.CaptchaVerifier;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Test integrations make security checks pass by themselves, so the app refuses
 * to start with them unless uber.auth.dev-integrations-allowed says otherwise.
 */
class DevIntegrationGuardTest {

    private static final TestKeys KEYS = TestKeys.generate();

    @ParameterizedTest
    @ValueSource(strings = {"1x0000000000000000000000000000000AA", "2x0000000000000000000000000000000AA",
            "3x0000000000000000000000000000000AA"})
    void aCloudflareTestSecretStopsTheStartUnlessAllowed(String testSecret) {
        assertThatThrownBy(() -> new CaptchaVerifier(
                AuthPropertiesFixture.withIntegrations(KEYS, testSecret, "dev-outbox", false), RestClient.builder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cloudflare test secret");

        assertThatCode(() -> new CaptchaVerifier(
                AuthPropertiesFixture.withIntegrations(KEYS, testSecret, "dev-outbox", true), RestClient.builder()))
                .as("local development opts in").doesNotThrowAnyException();
    }

    @Test
    void aRealSecretStartsWithoutTheFlag() {
        assertThatCode(() -> new CaptchaVerifier(
                AuthPropertiesFixture.withIntegrations(KEYS, "0x4AAAAAAA-real-looking-secret", "dev-outbox", false),
                RestClient.builder())).doesNotThrowAnyException();
    }

    @Test
    void theDevSmsOutboxStopsTheStartUnlessAllowed() {
        assertThatThrownBy(() -> SmsConfig.forProvider(AuthPropertiesFixture.withIntegrations(KEYS, "s", "dev-outbox", false), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("sends no SMS");
        assertThat(SmsConfig.forProvider(AuthPropertiesFixture.withIntegrations(KEYS, "s", "dev-outbox", true), null))
                .isNotNull();
        assertThatThrownBy(() -> SmsConfig.forProvider(AuthPropertiesFixture.withIntegrations(KEYS, "s", "carrier-pigeon", true), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Unknown");
    }
}
