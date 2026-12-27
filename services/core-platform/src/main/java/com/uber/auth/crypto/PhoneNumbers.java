package com.uber.auth.crypto;

import com.uber.auth.AuthProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Phone numbers in one canonical form (E.164, e.g. +919876543210) and their
 * keyed hash, which is what users.phone_hash stores and indexes.
 *
 * <p>The hash is HMAC-SHA256 with a secret pepper, not a plain SHA-256: there are
 * only about 10^10 phone numbers, so an unkeyed hash can be reversed by hashing
 * all of them. Without the pepper, a leaked table says nothing.
 */
@Component
public class PhoneNumbers {

    private static final Pattern E164 = Pattern.compile("\\+[1-9][0-9]{7,14}");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s().-]");

    private final SecretKeySpec pepper;

    public PhoneNumbers(AuthProperties properties) {
        byte[] key = Base64.getDecoder().decode(properties.phonePepper());
        if (key.length < 32) {
            throw new IllegalStateException("uber.auth.phone-pepper must be at least 32 bytes");
        }
        this.pepper = new SecretKeySpec(key, "HmacSHA256");
    }

    /**
     * "+91 98765-43210" and "+919876543210" both become "+919876543210", so one
     * number cannot open two accounts. Empty unless it is an international number
     * with a leading "+".
     */
    public static Optional<String> normalize(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String compact = SEPARATORS.matcher(input.strip()).replaceAll("");
        return E164.matcher(compact).matches() ? Optional.of(compact) : Optional.empty();
    }

    /** +91••••••3210, for showing it to its owner or in a test chat. */
    public static String masked(String e164Phone) {
        return e164Phone.substring(0, 3) + "••••••" + e164Phone.substring(e164Phone.length() - 4);
    }

    /** HMAC-SHA256(pepper, phone) as 64 lowercase hex characters. */
    public String hash(String e164Phone) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");   // not thread-safe: one per call
            mac.init(pepper);
            return HexFormat.of().formatHex(mac.doFinal(e164Phone.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** See KeyFingerprints. No number looks like this text, so it is nobody's hash. */
    String fingerprint() {
        return hash("fingerprint");
    }
}
