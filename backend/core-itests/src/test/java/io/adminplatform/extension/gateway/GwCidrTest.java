package io.adminplatform.extension.gateway;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GwCidrTest {
    @Test void matchesIpv4AndIpv6PrefixesAndHostBoundaries() {
        assertMatch("192.0.2.31/28", "192.0.2.16", "192.0.2.32");
        assertMatch("198.51.100.6/0", "255.255.255.255", "::1");
        assertMatch("192.0.2.1/32", "192.0.2.1", "192.0.2.2");
        assertMatch("2001:db8:abcd:1234::/61", "2001:db8:abcd:1237::ff", "2001:db8:abcd:1238::");
        assertMatch("2001:db8::1/0", "::", "192.0.2.1");
        assertMatch("2001:db8::1/128", "2001:0DB8:0:0:0:0:0:1", "2001:db8::2");
        assertMatch("2001:db8::192.0.2.1/128", "2001:db8::c000:201", "2001:db8::c000:200");
    }

    @Test void normalizesMappedIpv6AddressesAndNetworks() {
        assertEquals("192.0.2.5", GwCidr.format(GwCidr.address("::ffff:192.0.2.5")));
        assertMatch("192.0.2.0/24", "::ffff:c000:205", "::ffff:198.51.100.5");
        assertMatch("::ffff:192.0.2.5/120", "192.0.2.99", "198.51.100.99");
        assertMatch("::ffff:c000:201/128", "192.0.2.1", "192.0.2.2");
    }

    @Test void rejectsMalformedCidrAndNonNumericAddresses() {
        for (String invalid : List.of("", "127.0.0.1", "127.0.0.1/", "localhost/32", "example.com/24",
                " 127.0.0.1/32", "127.0.0.1/32 ", "192.0.2.1/33", "192.0.2.1/+2", "192.0.2.1/-1",
                "256.1.1.1/24", "127.1/8", "01.1.1.1/8", "2001:db8::/129", "[::1]/128",
                "::1%eth0/128", "1:2:3:4:5:6:7:8::/128", "1::2::3/64", ":::1/32", "2001:db8:/32")) {
            assertThrows(IllegalArgumentException.class, () -> GwCidr.parse(invalid), invalid);
        }
    }

    private static void assertMatch(String cidr, String allowed, String denied) {
        var rule = GwCidr.parse(cidr);
        assertTrue(rule.matches(GwCidr.address(allowed)), cidr);
        assertFalse(rule.matches(GwCidr.address(denied)), cidr);
    }
}
