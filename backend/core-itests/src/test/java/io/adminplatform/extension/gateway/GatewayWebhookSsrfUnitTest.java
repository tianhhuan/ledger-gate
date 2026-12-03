package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GatewayWebhookSsrfUnitTest {

    @Test
    void masksUrlsWithoutLeakingTokensQueryFragmentsOrUserinfo() {
        assertNull(GwWebhookSender.maskUrl(null));
        assertNull(GwWebhookSender.maskUrl("   "));
        assertEquals("****", GwWebhookSender.maskUrl("://not a url"));

        assertEquals("https://hooks.slack.com/services/****",
                GwWebhookSender.maskUrl("https://hooks.slack.com/services/T000/B000/SECRET_TOKEN?token=abc#frag"));
        assertEquals("https://example.com:8443/api/****",
                GwWebhookSender.maskUrl("https://user:pass@example.com:8443/api/v1/webhook?secret=123#section"));
        assertEquals("https://example.com/webhook",
                GwWebhookSender.maskUrl("https://example.com/webhook?token=secret#frag"));
        assertEquals("https://example.com",
                GwWebhookSender.maskUrl("https://example.com/?token=secret"));
        assertEquals("https://example.com:9443",
                GwWebhookSender.maskUrl("https://admin:pwd@example.com:9443"));
    }

    @Test
    void computesExpectedHmacSha256Signature() throws Exception {
        String secret = "whsec_test_secret_123";
        String timestamp = "1733100000";
        String body = "{\"event\":\"gw.alert.test\",\"ok\":true}";

        String actual = GwWebhookSender.sign(secret, timestamp, body);
        assertTrue(actual.matches("^sha256=[0-9a-f]{64}$"));

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = "sha256=" + HexFormat.of().formatHex(
                mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, actual);
    }

    @Test
    void blocksPrivateLoopbackLinkLocalCgnatUlaAndInvalidUrlsWhenAllowPrivateFalse() throws Exception {
        Vertx vertx = Vertx.vertx();
        WebClient web = WebClient.create(vertx);
        try {
            GwWebhookSender strictSender = new GwWebhookSender(vertx, web, false, 3_000);
            List<String> blocked = List.of(
                    "http://127.0.0.1:8080/hook",
                    "http://localhost:8080/hook",
                    "http://169.254.169.254/latest/meta-data",
                    "http://" + InetAddress.getByAddress(new byte[]{10, 0, 0, 1}).getHostAddress() + "/hook",
                    "http://" + InetAddress.getByAddress(new byte[]{(byte) 172, 16, 0, 1}).getHostAddress() + "/hook",
                    "http://" + InetAddress.getByAddress(new byte[]{(byte) 192, (byte) 168, 1, 1}).getHostAddress() + "/hook",
                    "http://100.64.0.1/hook",
                    "http://[::1]:8080/hook",
                    "http://[fc00::1]/hook",
                    "http://[::ffff:127.0.0.1]/hook",
                    "file:///etc/passwd",
                    "https://user:pass@192.0.2.1/hook");
            for (String url : blocked) {
                Throwable err = assertThrows(Exception.class, () -> await(strictSender.validateTargetUrl(url)),
                        "Expected SSRF block for " + url);
                assertInstanceOf(ApiException.class, err, "Expected ApiException for " + url);
                assertEquals(400, ((ApiException) err).status(), "Expected 400 for " + url);
            }

            // Direct InetAddress check for IPv4 CGNAT boundary, IPv6 ULA, and IPv4-mapped IPv6
            assertTrue(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("100.64.0.1")));
            assertTrue(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("100.127.255.254")));
            assertFalse(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("100.63.255.254")));
            assertFalse(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("100.128.0.1")));
            assertTrue(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("fd12:3456:789a::1")));
            assertTrue(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("169.254.169.254")));
            assertFalse(GwWebhookSender.isDisallowedAddress(InetAddress.getByName("192.0.2.1")));

            // Public IP literal succeeds even without external DNS
            var allowed = await(strictSender.validateTargetUrl("https://192.0.2.1/services/T1/B2"));
            assertEquals("192.0.2.1", allowed.getHost());

            // allowPrivate=true permits loopback/private targets while still enforcing scheme and userinfo rules
            GwWebhookSender permissiveSender = new GwWebhookSender(vertx, web, true, 3_000);
            assertEquals("127.0.0.1", await(permissiveSender.validateTargetUrl("http://127.0.0.1:8080/hook")).getHost());
            assertEquals("localhost", await(permissiveSender.validateTargetUrl("http://localhost:8080/hook")).getHost());
            assertEquals("[::1]", await(permissiveSender.validateTargetUrl("http://[::1]:8080/hook")).getHost());
            assertInstanceOf(ApiException.class, assertThrows(ApiException.class,
                    () -> await(permissiveSender.validateTargetUrl("file:///etc/passwd"))));
            assertInstanceOf(ApiException.class, assertThrows(ApiException.class,
                    () -> await(permissiveSender.validateTargetUrl("http://user:pass@127.0.0.1/hook"))));
        } finally {
            web.close();
            await(vertx.close());
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        try {
            return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException wrapped) {
            if (wrapped.getCause() instanceof Exception ex) throw ex;
            throw wrapped;
        }
    }
}
