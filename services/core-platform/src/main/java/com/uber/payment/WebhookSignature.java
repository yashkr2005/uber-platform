package com.uber.payment;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Is this message really from the payment provider? Its header says
 * {@code t=<seconds>,v1=<HMAC-SHA256 of "<seconds>.<body>">}, with a key only the
 * provider and we have.
 *
 * <p>Calculated from the bytes as they came. Read as JSON and written again, the same
 * content has other spaces, and either every message is refused or somebody "fixes" that by
 * not checking. The time is inside the signature: a recorded message cannot be sent
 * again next week.
 */
final class WebhookSignature {

    static final Duration MAX_AGE = Duration.ofMinutes(5);
    private static final Pattern HEADER = Pattern.compile("t=([0-9]{1,12}),v1=([0-9a-f]{64})");

    enum Check { VALID, FORGED, TOO_OLD }

    private final List<SecretKeySpec> keys;

    /** @param others accepted too, while the provider changes to a new one */
    WebhookSignature(String secret, List<String> others) {
        this.keys = Stream.concat(Stream.of(secret), others.stream())
                .map(key -> new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).toList();
    }

    Check check(String header, byte[] body, Instant now) {
        Matcher parts = HEADER.matcher(header == null ? "" : header);
        if (!parts.matches()) {
            return Check.FORGED;
        }
        // Compared in constant time: how long a wrong answer takes must not tell how much of it was right.
        byte[] theirs = HexFormat.of().parseHex(parts.group(2));
        if (keys.stream().noneMatch(key -> MessageDigest.isEqual(theirs, sign(key, parts.group(1), body)))) {
            return Check.FORGED;
        }
        Duration age = Duration.between(Instant.ofEpochSecond(Long.parseLong(parts.group(1))), now).abs();   // a clock may also be ahead
        return age.compareTo(MAX_AGE) <= 0 ? Check.VALID : Check.TOO_OLD;
    }

    private static byte[] sign(SecretKeySpec key, String seconds, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((seconds + ".").getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has HmacSHA256
        }
    }
}
