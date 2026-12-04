package io.adminplatform.infra;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM symmetric encryption service initialized with an explicit Base64 or raw 32-byte key.
 */
public final class AesGcmCryptoService {
    private static final int KEY_BYTES = 32;
    private static final int IV_SIZE = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public AesGcmCryptoService(String base64MasterKey) {
        if (base64MasterKey == null || base64MasterKey.isBlank()) {
            throw new IllegalArgumentException("Master key must not be blank");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64MasterKey);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Master key must be Base64", failure);
        }
        if (decoded.length != KEY_BYTES) {
            throw new IllegalArgumentException("Master key must decode to exactly 32 bytes");
        }
        this.key = new SecretKeySpec(decoded, "AES");
    }

    public AesGcmCryptoService(byte[] rawMasterKey) {
        Objects.requireNonNull(rawMasterKey, "rawMasterKey");
        if (rawMasterKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("Master key must be exactly 32 bytes");
        }
        this.key = new SecretKeySpec(rawMasterKey.clone(), "AES");
    }

    public Encrypted encrypt(String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");
        try {
            byte[] iv = new byte[IV_SIZE];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new Encrypted(
                    Base64.getEncoder().encodeToString(sealed),
                    Base64.getEncoder().encodeToString(iv),
                    1);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not encrypt payload", failure);
        }
    }

    public String decrypt(String ciphertext, String iv) {
        Objects.requireNonNull(ciphertext, "ciphertext");
        Objects.requireNonNull(iv, "iv");
        try {
            byte[] ivBytes = Base64.getDecoder().decode(iv);
            if (ivBytes.length != IV_SIZE) {
                throw new IllegalArgumentException("IV must decode to 12 bytes");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, ivBytes));
            byte[] plain = cipher.doFinal(Base64.getDecoder().decode(ciphertext));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException badInput) {
            throw badInput;
        } catch (Exception failure) {
            throw new IllegalStateException("Could not decrypt payload", failure);
        }
    }

    public record Encrypted(String ciphertext, String iv, int keyVersion) {}
}
