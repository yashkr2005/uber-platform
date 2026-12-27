package com.uber.common.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Secret keys for HMAC-SHA256: a signature proves that a text was written by us, and cannot
 * be calculated without the key.
 *
 * <p>One key is in use. The others are accepted too, so that a key can be changed while
 * people use the app, in three steps: the new key goes to the others, on all pods; then the
 * two change places; then the old one is removed, once nothing signed with it is left
 * (docs/KEYS.md).
 */
public final class HmacKeys {

    private final List<SecretKeySpec> keys = new ArrayList<>();

    /** @param setting its name, for the error message; the value itself never appears in one */
    public HmacKeys(String inUse, List<String> others, String setting) {
        keys.add(key(inUse, setting));
        others.forEach(other -> keys.add(key(other, setting + " (one of the others)")));
    }

    private static SecretKeySpec key(String base64, String setting) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(setting + " is not base64");
        }
        if (bytes.length < 32) {
            throw new IllegalArgumentException(setting + " must be at least 32 bytes (openssl rand -base64 32)");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    /** With the key in use. */
    public byte[] sign(String text) {
        return sign(keys.getFirst(), text);
    }

    /** With each key that is accepted. */
    public List<byte[]> signatures(String text) {
        return keys.stream().map(key -> sign(key, text)).toList();
    }

    private static byte[] sign(SecretKeySpec key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has HMAC-SHA256
        }
    }
}
