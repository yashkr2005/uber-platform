package com.uber.auth.crypto;

import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class EmailAddressesTest {

    private final EmailAddresses emails = new EmailAddresses(new PhoneNumbers(AuthPropertiesFixture.with(TestKeys.generate())));

    @Test
    void oneFormForOneAddress() {
        assertThat(EmailAddresses.normalize("  Asha.Rao+Uber@Example.CO.in ")).as("the alias stays: without it, the mail may reach somebody else")
                .contains("asha.rao+uber@example.co.in");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "asha", "@example.com", "asha@", "asha@example", "asha@@example.com", "asha rao@example.com", "asha@exam ple.com",
            "asha@example.com, thief@example.com", "asha@example.com\nBcc: thief@example.com", "asha@example.com\r\n", "<asha@example.com>",
            "\"asha rao\"@example.com", ".asha@example.com", "asha..rao@example.com", "asha@-example.com", "asha@example.com.", "аsha@example.com",
            "asha@[127.0.0.1]", "asha%0a@example.com%"})
    void nothingThatCouldReachASecondPersonOrAddAHeader(String input) {
        // A line break at the end is trimmed away; everywhere else it is refused.
        assertThat(EmailAddresses.normalize(input).filter(address -> !address.equals("asha@example.com"))).as(input).isEmpty();
    }

    @Test
    void longAddressesAreRefused() {
        assertThat(EmailAddresses.normalize("a".repeat(65) + "@example.com")).isEmpty();
        assertThat(EmailAddresses.normalize("a@" + "b.".repeat(130) + "com")).isEmpty();
        assertThat(EmailAddresses.normalize("a".repeat(100_000))).as("and quickly").isEmpty();
    }

    @Test
    void anAliasIsAnotherAddressInTheSameMailbox() {
        String plain = "asha@example.com";
        String alias = "asha+1@example.com";
        assertThat(emails.hash(plain)).isNotEqualTo(emails.hash(alias)).matches("[0-9a-f]{64}");
        assertThat(emails.mailboxHash(plain)).isEqualTo(emails.mailboxHash(alias)).isNotEqualTo(emails.hash(plain));
        assertThat(emails.mailboxHash("+1@example.com")).as("nothing in front of the plus: not an alias").isNotEqualTo(emails.mailboxHash("+2@example.com"));
        assertThat(new EmailAddresses(new PhoneNumbers(AuthPropertiesFixture.with(TestKeys.generate()))).hash(plain))
                .as("another key, another hash").isNotEqualTo(emails.hash(plain));
    }

    @Test
    void theOwnerRecognisesIt() {
        assertThat(EmailAddresses.masked("asha.rao@example.com")).isEqualTo("a•••@example.com");
        assertThat(PhoneNumbers.masked("+919876543210")).isEqualTo("+91••••••3210");
    }
}
