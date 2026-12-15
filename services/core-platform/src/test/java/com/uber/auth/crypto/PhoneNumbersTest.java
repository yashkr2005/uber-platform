package com.uber.auth.crypto;

import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class PhoneNumbersTest {

    private static final TestKeys KEYS = TestKeys.generate();
    private final PhoneNumbers phones = new PhoneNumbers(AuthPropertiesFixture.with(KEYS));

    @ParameterizedTest
    @ValueSource(strings = {"+919876543210", "+91 98765 43210", "+91-98765-43210", " +91 (98765) 43210 ", "+91.98765.43210"})
    void writingStylesOfOneNumberBecomeTheSameNumber(String input) {
        assertThat(PhoneNumbers.normalize(input)).hasValue("+919876543210");
    }

    @ParameterizedTest
    @ValueSource(strings = {"919876543210", "+091234567", "+1234567", "+1234567890123456", "+91abc4567890", "", " "})
    void somethingThatIsNotAnInternationalNumberIsRefused(String input) {
        assertThat(PhoneNumbers.normalize(input)).isEmpty();
    }

    @Test
    void nullIsRefused() {
        assertThat(PhoneNumbers.normalize(null)).isEmpty();
    }

    @Test
    void hashIsKeyedLowercaseHexAndNotAPlainSha256() throws Exception {
        String hash = phones.hash("+919876543210");
        String plain = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest("+919876543210".getBytes(StandardCharsets.UTF_8)));

        assertThat(hash).matches("[0-9a-f]{64}").isNotEqualTo(plain);
        assertThat(phones.hash("+919876543210")).as("stable, so it can be looked up").isEqualTo(hash);
        PhoneNumbers otherPepper = new PhoneNumbers(AuthPropertiesFixture.with(TestKeys.generate()));
        assertThat(otherPepper.hash("+919876543210")).as("useless without the pepper").isNotEqualTo(hash);
    }
}
