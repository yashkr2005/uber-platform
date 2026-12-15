package com.uber.auth.crypto;

import com.uber.auth.AuthProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/**
 * AES-256-GCM for personal data the app must read back later (users.phone_encrypted,
 * for masked calls and SMS). Stored as nonce (12 bytes) || ciphertext || tag
 * (16 bytes), as the V1 schema expects.
 *
 * <p>The row's ID is bound in as "additional authenticated data": a ciphertext
 * copied onto another user's row fails to decrypt instead of revealing a number.
 * {@link #KEY_VERSION} goes into users.pii_key_version, so the key can be rotated
 * later without a schema change.
 */
@Component
public class PiiCipher {

    public static final short KEY_VERSION = 1;

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public PiiCipher(AuthProperties properties) {
        byte[] raw = Base64.getDecoder().decode(properties.piiKey());
        if (raw.length != 32) {
            throw new IllegalStateException("uber.auth.pii-key must be exactly 32 bytes (AES-256)");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    public byte[] encrypt(String plaintext, UUID owner) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);   // never reuse a nonce with the same key: random 96 bits per message
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(owner));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    /** Throws if the data was changed, belongs to another owner or used another key. */
    public String decrypt(byte[] stored, UUID owner) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
            cipher.updateAAD(aad(owner));
            byte[] plain = cipher.doFinal(Arrays.copyOfRange(stored, NONCE_BYTES, stored.length));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM decryption failed", e);
        }
    }

    private static byte[] aad(UUID owner) {
        return ByteBuffer.allocate(16).putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits()).array();
    }
}
