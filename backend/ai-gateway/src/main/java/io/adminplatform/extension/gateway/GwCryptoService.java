package io.adminplatform.extension.gateway;

import io.adminplatform.infra.AesGcmCryptoService;
import org.slf4j.LoggerFactory;

public final class GwCryptoService {
    private final AesGcmCryptoService delegate;

    public GwCryptoService(String configuredKey) {
        String value = System.getenv("GW_MASTER_KEY");
        if (value == null || value.isBlank()) {
            value = configuredKey;
            if (value == null || value.isBlank())
                throw new IllegalStateException("Set GW_MASTER_KEY (base64 32-byte key) or explicit GW_MASTER_KEY_CONFIG for local development");
            LoggerFactory.getLogger(GwCryptoService.class).warn("Using explicit GW_MASTER_KEY_CONFIG; configure GW_MASTER_KEY for production");
        }
        try {
            this.delegate = new AesGcmCryptoService(value);
        } catch (IllegalArgumentException failure) {
            if ("Master key must be Base64".equals(failure.getMessage())) {
                throw new IllegalArgumentException("Gateway master key must be Base64", failure.getCause());
            }
            if ("Master key must decode to exactly 32 bytes".equals(failure.getMessage())) {
                throw new IllegalArgumentException("Gateway master key must decode to exactly 32 bytes");
            }
            throw failure;
        }
    }

    public Encrypted encrypt(String plaintext) {
        AesGcmCryptoService.Encrypted encrypted = delegate.encrypt(plaintext);
        return new Encrypted(encrypted.ciphertext(), encrypted.iv(), encrypted.keyVersion());
    }

    public String decrypt(String ciphertext, String iv) {
        return delegate.decrypt(ciphertext, iv);
    }

    public record Encrypted(String ciphertext, String iv, int keyVersion) {}
}
