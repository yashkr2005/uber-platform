package com.uber.pricing;

import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * Turns a quote into text the rider's phone can keep, and back:
 * <pre>
 *   v1.&lt;the quote as JSON, base64url&gt;.&lt;HMAC-SHA256 of everything before the last dot, base64url&gt;
 * </pre>
 * Everybody can read it; nobody without the key can change a single character
 * of it. "v1" names the format and the key, so both can be replaced later while
 * older quotes are still valid.
 */
final class QuoteTokens {

    private static final String PREFIX = "v1.";
    /** A real token has about 700 characters. */
    private static final int MAX_LENGTH = 2_048;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final SecretKeySpec key;
    private final JsonMapper json;

    QuoteTokens(String signingKey, JsonMapper json) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(signingKey);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("uber.pricing.quote.signing-key is not base64");   // never the value itself
        }
        if (bytes.length < 32) {
            throw new IllegalArgumentException("uber.pricing.quote.signing-key must be at least 32 bytes (openssl rand -base64 32)");
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
        this.json = json;
    }

    String sign(Quote quote) {
        String signed = PREFIX + ENCODER.encodeToString(json.writeValueAsBytes(quote));
        return signed + '.' + ENCODER.encodeToString(hmac(signed));
    }

    /**
     * The quote, if we signed exactly this text. The signature is checked before
     * anything is decoded, and in constant time: comparing byte by byte would
     * tell an attacker how many bytes of a guess were right.
     *
     * @throws ApiException 400 QUOTE_INVALID, without saying what is wrong with it
     */
    Quote read(String token) {
        int dot = token == null || token.length() > MAX_LENGTH ? -1 : token.lastIndexOf('.');
        if (dot < 0 || !token.startsWith(PREFIX)) {
            throw invalid();
        }
        String signed = token.substring(0, dot);
        // Our signature as text, not theirs as bytes: base64 has several spellings of the same bytes.
        byte[] ours = ENCODER.encode(hmac(signed));
        if (!MessageDigest.isEqual(ours, token.substring(dot + 1).getBytes(StandardCharsets.UTF_8))) {
            throw invalid();
        }
        try {
            return json.readValue(DECODER.decode(signed.substring(PREFIX.length())), Quote.class);
        } catch (JacksonException | IllegalArgumentException e) {
            throw invalid();   // signed by us, but by a version with other fields
        }
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "QUOTE_INVALID", "This price is not valid; ask for a new one");
    }

    private byte[] hmac(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has HMAC-SHA256
        }
    }
}
