package io.adminplatform.extension.gateway;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GwClientIpResolverTest {
    private final GwClientIpResolver trusted = new GwClientIpResolver("192.0.2.0/24, 2001:db8::/32");

    @Test void ignoresForwardingFromUntrustedPeers() {
        assertEquals("192.0.2.5", resolve(new GwClientIpResolver(""), "::ffff:192.0.2.5", "203.0.113.1", "203.0.113.2"));
        assertEquals("198.51.100.1", resolve(trusted, "198.51.100.1", "203.0.113.1", "203.0.113.2"));
        assertEquals("", resolve(trusted, null, "203.0.113.1", "203.0.113.2"));
    }

    @Test void walksAllHeadersFromTheRightAndReturnsLeftmostWhenAllTrusted() {
        assertEquals("198.51.100.5", GwCidr.format(trusted.resolve("::ffff:192.0.2.5",
                List.of("192.0.2.1, ::ffff:198.51.100.5", " 2001:db8::20 , 192.0.2.2"), null)));
        assertEquals("192.0.2.9", resolve(trusted, "192.0.2.5", "192.0.2.9, 192.0.2.2", null));
        assertEquals("203.0.113.1", resolve(trusted, "192.0.2.5", "bad-left, 203.0.113.1", null));
    }

    @Test void fallsBackToRealIpOnlyForMissingOrEmptyXffAndFailsSafelyOnMalformedChains() {
        assertEquals("192.0.2.1", resolve(trusted, "192.0.2.5", null, "::ffff:192.0.2.1"));
        assertEquals("192.0.2.1", resolve(trusted, "192.0.2.5", "  ", "192.0.2.1"));
        assertEquals("192.0.2.5", resolve(trusted, "192.0.2.5", null, "hostname"));
        assertEquals("192.0.2.5", resolve(trusted, "192.0.2.5", "192.0.2.1, bad, 192.0.2.2", "192.0.2.2"));
        assertEquals("192.0.2.5", resolve(trusted, "192.0.2.5", "192.0.2.1,,192.0.2.2", null));
    }

    @Test void rejectsInvalidProxyConfiguration() {
        for (String config : List.of("192.0.2.0/24,", "example.com/24", "192.0.2.1")) {
            var error = assertThrows(IllegalArgumentException.class, () -> new GwClientIpResolver(config));
            assertTrue(error.getMessage().contains(GwClientIpResolver.SETTING));
        }
    }

    private static String resolve(GwClientIpResolver resolver, String peer, String xff, String realIp) {
        return GwCidr.format(resolver.resolve(peer, xff == null ? List.of() : List.of(xff), realIp));
    }
}
