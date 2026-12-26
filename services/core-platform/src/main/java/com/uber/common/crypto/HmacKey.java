package com.uber.common.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

/** A secret key for HMAC-SHA256: proves that a text was written by us, and cannot be calculated without the key. */
public final class HmacKey {

    private final SecretKeySpec key;

    /** @param setting its name, for the error message; the value itself never appears in one */
    public HmacKey(String base64, String setting) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(setting + " is not base64");
        }
        if (bytes.length < 32) {
            throw new IllegalArgumentException(setting + " must be at least 32 bytes (openssl rand -base64 32)");
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
    }

    public byte[] sign(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has HMAC-SHA256
        }
    }
}
