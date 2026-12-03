package io.adminplatform.itests;

import io.adminplatform.extension.gateway.GwCryptoService;
import io.adminplatform.extension.gateway.VirtualKeyCodec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GatewayPrimitivesTest {
    private static final String TEST_KEY = TestEnvironment.randomGatewayMasterKey();

    @Test
    void encryptsWithIndependentIvAndRoundTrips() {
        var crypto = new GwCryptoService(TEST_KEY);
        var first = crypto.encrypt("provider-secret");
        var second = crypto.encrypt("provider-secret");
        assertNotEquals(first.iv(), second.iv());
        assertNotEquals(first.ciphertext(), second.ciphertext());
        assertEquals("provider-secret", crypto.decrypt(first.ciphertext(), first.iv()));
        assertEquals("provider-secret", crypto.decrypt(second.ciphertext(), second.iv()));
    }

    @Test
    void virtualKeyHasOneTimeFormatAndSha256Fingerprint() {
        var codec = new VirtualKeyCodec();
        var issued = codec.issue();
        assertTrue(issued.plaintext().matches("sk-hub-[A-Za-z0-9]{48}"));
        assertEquals(VirtualKeyCodec.sha256(issued.plaintext()), issued.hash());
        assertTrue(issued.masked().startsWith("sk-hub-"));
        assertFalse(issued.masked().contains(issued.plaintext()));
        assertNotEquals(issued.hash(), codec.issue().hash());
    }
}
