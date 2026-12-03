package io.adminplatform.extension.gateway;

import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.LoggerFactory;

public final class GwCryptoService {
    private static final int IV_SIZE = 12;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public GwCryptoService(String configuredKey) {
        String value = System.getenv("GW_MASTER_KEY");
        if (value == null || value.isBlank()) {
            value = configuredKey;
            if (value == null || value.isBlank())
                throw new IllegalStateException("Set GW_MASTER_KEY (base64 32-byte key) or explicit GW_MASTER_KEY_CONFIG for local development");
            LoggerFactory.getLogger(GwCryptoService.class).warn("Using explicit GW_MASTER_KEY_CONFIG; configure GW_MASTER_KEY for production");
        }
        byte[] decoded;
        try { decoded = Base64.getDecoder().decode(value); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("Gateway master key must be Base64", failure); }
        if (decoded.length != 32) throw new IllegalArgumentException("Gateway master key must decode to exactly 32 bytes");
        key = new SecretKeySpec(decoded, "AES");
    }

    public Encrypted encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_SIZE]; random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return new Encrypted(Base64.getEncoder().encodeToString(cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
                    Base64.getEncoder().encodeToString(iv), 1);
        } catch (Exception failure) { throw new IllegalStateException("Could not encrypt provider credential", failure); }
    }

    public String decrypt(String ciphertext, String iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.getDecoder().decode(iv)));
            return new String(cipher.doFinal(Base64.getDecoder().decode(ciphertext)), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception failure) { throw new IllegalStateException("Could not decrypt provider credential", failure); }
    }

    public record Encrypted(String ciphertext, String iv, int keyVersion) {}
}
