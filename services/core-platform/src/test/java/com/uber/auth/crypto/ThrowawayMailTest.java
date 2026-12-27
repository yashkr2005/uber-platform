package com.uber.auth.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ThrowawayMailTest {

    private final ThrowawayMail throwaway = new ThrowawayMail();

    @ParameterizedTest
    @ValueSource(strings = {"asha@mailinator.com", "asha@10minutemail.com", "asha@anything.mailinator.com", "asha@a.b.yopmail.com"})
    void addressesForAFewMinutesAreKnown(String address) {
        assertThat(throwaway.isFrom(address)).isTrue();
    }

    /** A newer list with a mistake in it would lock real people out. */
    @ParameterizedTest
    @ValueSource(strings = {"gmail.com", "googlemail.com", "outlook.com", "hotmail.com", "live.com", "yahoo.com", "yahoo.co.in", "ymail.com", "icloud.com", "me.com",
            "rediffmail.com", "zoho.com", "zohomail.in", "proton.me", "protonmail.com", "aol.com", "gmx.net", "gmx.de", "web.de", "fastmail.com", "mail.com", "iitb.ac.in",
            "example.com", "notmailinator.example", "uber-platform.test"})
    void realMailboxesAreNot(String domain) {
        assertThat(throwaway.isFrom("asha@" + domain)).isFalse();
    }

    @Test
    void theListIsWholeAndHasOnlyDomains() {
        assertThat(throwaway.domains()).hasSizeGreaterThan(5_000)
                .allMatch(d -> d.matches("([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z0-9-]{2,63}"), "a domain, not a whole country such as \"in\"")
                .doesNotContain("co.in", "co.uk", "com.au", "ac.in");
    }
}
