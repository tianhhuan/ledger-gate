package io.adminplatform.infra;

import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class AesGcmCryptoServiceTest {
    @Test
    void encryptsWithDistinctIvAndDecryptsRoundTrip() {
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        String b64 = Base64.getEncoder().encodeToString(rawKey);

        var service = new AesGcmCryptoService(b64);
        var first = service.encrypt("hello-中文-secret");
        var second = service.encrypt("hello-中文-secret");
        assertNotEquals(first.iv(), second.iv());
        assertNotEquals(first.ciphertext(), second.ciphertext());
        assertEquals(1, first.keyVersion());
        assertEquals("hello-中文-secret", service.decrypt(first.ciphertext(), first.iv()));
        assertEquals("hello-中文-secret", service.decrypt(second.ciphertext(), second.iv()));

        var rawService = new AesGcmCryptoService(rawKey);
        assertEquals("hello-中文-secret", rawService.decrypt(first.ciphertext(), first.iv()));
    }

    @Test
    void rejectsInvalidKeysAndIvs() {
        assertThrows(IllegalArgumentException.class, () -> new AesGcmCryptoService(" "));
        assertThrows(IllegalArgumentException.class, () -> new AesGcmCryptoService("not-base64!"));
        assertThrows(IllegalArgumentException.class, () -> new AesGcmCryptoService(Base64.getEncoder().encodeToString(new byte[16])));
        assertThrows(IllegalArgumentException.class, () -> new AesGcmCryptoService(new byte[16]));

        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        var service = new AesGcmCryptoService(rawKey);
        var enc = service.encrypt("abc");
        assertThrows(IllegalArgumentException.class, () -> service.decrypt(enc.ciphertext(), Base64.getEncoder().encodeToString(new byte[8])));
    }
}
