package com.uber.auth.crypto;

import com.uber.auth.AuthProperties;
import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * AES-256-GCM for personal data the app must read back later (users.phone_encrypted,
 * for masked calls and SMS). Stored as nonce (12 bytes) || ciphertext || tag
 * (16 bytes), as the V1 schema expects.
 *
 * <p>The row's ID is bound in as "additional authenticated data": a ciphertext
 * copied onto another user's row fails to decrypt instead of revealing a number.
 *
 * <p>Always encrypts with the key in use. Reads with the others too, while the key is being
 * changed (docs/KEYS.md): a wrong key never gives a wrong text, GCM notices it, so
 * trying one after the other is safe. {@link #keyVersion()} goes into users.pii_key_version,
 * where {@link PiiReencryption} finds what still has to be written again.
 */
@Component
public class PiiCipher {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The one in use comes first. */
    private final List<SecretKeySpec> keys = new ArrayList<>();
    private final short keyVersion;

    public PiiCipher(AuthProperties properties) {
        keys.add(key(properties.piiKey(), "uber.auth.pii-key"));
        properties.piiOtherKeys().forEach(other -> keys.add(key(other, "each of uber.auth.pii-other-keys")));
        this.keyVersion = properties.piiKeyVersion();
    }

    private static SecretKeySpec key(String base64, String setting) {
        byte[] raw = Base64.getDecoder().decode(base64);
        if (raw.length != 32) {
            throw new IllegalStateException(setting + " must be exactly 32 bytes (AES-256)");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /** What is stored where a deleted account had its number: the column wants 28 bytes. No key reads it. */
    public static byte[] nothing() {
        return new byte[NONCE_BYTES + TAG_BITS / 8];
    }

    /** The number of the key that {@link #encrypt} uses. */
    public short keyVersion() {
        return keyVersion;
    }

    /** Of the key in use, see KeyFingerprints. Calculated with it, and tells nothing about it. */
    String fingerprint() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keys.getFirst().getEncoded(), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal("fingerprint".getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has HMAC-SHA256
        }
    }

    public byte[] encrypt(String plaintext, UUID owner) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);   // never reuse a nonce with the same key: random 96 bits per message
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.getFirst(), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(owner));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    /** Throws if the data was changed, belongs to another owner or used a key we do not have. */
    public String decrypt(byte[] stored, UUID owner) {
        GeneralSecurityException last = null;
        for (SecretKeySpec key : keys) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
                cipher.updateAAD(aad(owner));
                byte[] plain = cipher.doFinal(Arrays.copyOfRange(stored, NONCE_BYTES, stored.length));
                return new String(plain, StandardCharsets.UTF_8);
            } catch (AEADBadTagException e) {
                last = e;   // not this key
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new IllegalStateException("AES-GCM decryption failed", e);
            }
        }
        throw new IllegalStateException("AES-GCM decryption failed", last);
    }

    private static byte[] aad(UUID owner) {
        return ByteBuffer.allocate(16).putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits()).array();
    }
}
