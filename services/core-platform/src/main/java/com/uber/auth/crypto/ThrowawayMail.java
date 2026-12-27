package com.uber.auth.crypto;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Knows the mail services that hand out addresses for a few minutes. With one of them, everybody
 * has as many mailboxes as they like, and nobody can be reached there about their account later.
 * The list can never be complete; it only makes accounts in large numbers more work.
 */
@Component
public class ThrowawayMail {

    private final Set<String> domains;

    public ThrowawayMail() {
        try {
            domains = new ClassPathResource("mail/throwaway-domains.txt").getContentAsString(StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.startsWith("#")).collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @param address normalized ({@link EmailAddresses#normalized}) */
    public boolean isFrom(String address) {
        // Also names below a listed one: most of these services take mail for all of them.
        for (String domain = address.substring(address.lastIndexOf('@') + 1); ; ) {
            if (domains.contains(domain)) {
                return true;
            }
            int dot = domain.indexOf('.');
            if (dot < 0) {
                return false;
            }
            domain = domain.substring(dot + 1);
        }
    }

    Set<String> domains() {
        return domains;
    }
}
