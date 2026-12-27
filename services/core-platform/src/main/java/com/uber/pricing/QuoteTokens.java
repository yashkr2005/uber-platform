package com.uber.pricing;

import com.uber.common.crypto.HmacKeys;
import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;

/**
 * Turns a quote into text the rider's phone can keep, and back:
 * <pre>
 *   v1.&lt;the quote as JSON, base64url&gt;.&lt;HMAC-SHA256 of everything before the last dot, base64url&gt;
 * </pre>
 * Everybody can read it; nobody without the key can change a single character
 * of it. "v1" names the format. The key can be changed while older quotes are still
 * valid: see HmacKeys.
 */
final class QuoteTokens {

    private static final String PREFIX = "v1.";
    /** A real token has about 700 characters. */
    private static final int MAX_LENGTH = 2_048;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final HmacKeys keys;
    private final JsonMapper json;

    QuoteTokens(String signingKey, List<String> otherKeys, JsonMapper json) {
        this.keys = new HmacKeys(signingKey, otherKeys, "uber.pricing.quote.signing-key");
        this.json = json;
    }

    String sign(Quote quote) {
        String signed = PREFIX + ENCODER.encodeToString(json.writeValueAsBytes(quote));
        return signed + '.' + ENCODER.encodeToString(keys.sign(signed));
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
        byte[] theirs = token.substring(dot + 1).getBytes(StandardCharsets.UTF_8);
        if (keys.signatures(signed).stream().noneMatch(ours -> MessageDigest.isEqual(ENCODER.encode(ours), theirs))) {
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
}
