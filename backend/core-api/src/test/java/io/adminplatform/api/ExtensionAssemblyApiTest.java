package io.adminplatform.api;

import io.adminplatform.api.AuthCommands.Identity;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ExtensionAssemblyApiTest {
    private interface CheckoutStrategy {}

    @Test
    void exclusiveServiceRegistrationRejectsDuplicatesAndRequireServiceFailsWhenMissing() {
        var context = new ExtensionContext();
        assertThrows(IllegalStateException.class, () -> context.requireService(CheckoutStrategy.class));

        CheckoutStrategy b2c = new CheckoutStrategy() {};
        CheckoutStrategy b2b2c = new CheckoutStrategy() {};
        context.registerExclusiveService(CheckoutStrategy.class, b2c);
        assertSame(b2c, context.requireService(CheckoutStrategy.class));
        assertSame(b2c, context.getService(CheckoutStrategy.class).orElseThrow());

        IllegalStateException conflict = assertThrows(IllegalStateException.class,
                () -> context.registerExclusiveService(CheckoutStrategy.class, b2b2c));
        assertTrue(conflict.getMessage().contains(CheckoutStrategy.class.getName()));

        assertThrows(IllegalStateException.class, () -> context.registerService(CheckoutStrategy.class, b2b2c));
    }

    @Test
    void authenticatorRegistrationIsUniquePerScheme() {
        var context = new ExtensionContext();
        RealmAuthenticator mallAuth = new RealmAuthenticator() {
            @Override public String scheme() { return "MallBearerAuth"; }
            @Override public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
                return Future.succeededFuture();
            }
        };
        context.registerAuthenticator(mallAuth);
        assertSame(mallAuth, context.getAuthenticator("MallBearerAuth").orElseThrow());
        assertTrue(context.getAuthenticator("Missing").isEmpty());
        assertEquals(Set.of("MallBearerAuth"), context.authenticators().keySet());

        RealmAuthenticator duplicate = new RealmAuthenticator() {
            @Override public String scheme() { return "MallBearerAuth"; }
            @Override public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
                return Future.succeededFuture();
            }
        };
        assertThrows(IllegalStateException.class, () -> context.registerAuthenticator(duplicate));
    }

    @Test
    void identityImplementsAuthPrincipalWithAdminRealmAndPlatformScope() {
        Actor actor = new Actor("42", "alice", "10", false, "v1", 10L, false,
                Set.of("10"), Set.of(), Set.of("2"), Set.of("3"), Set.of("sys:user:list"));
        Identity identity = new Identity(actor, "sid-abc");

        AuthPrincipal principal = identity;
        assertEquals(42L, principal.id());
        assertEquals("admin", principal.realm());
        assertEquals("alice", principal.subjectName());
        assertEquals("sid-abc", principal.sessionId());
        assertEquals(TenantScope.platform(), principal.tenantScope());
        assertNull(principal.tenantScope().merchantId());
        assertTrue(principal.permits("sys:user:list"));
        assertFalse(principal.permits("sys:user:delete"));

        TenantScope single = TenantScope.singleMerchant(9001L, "WEAPP");
        assertEquals(0L, single.tenantId());
        assertEquals(9001L, single.merchantId());
        assertEquals("WEAPP", single.channel());
    }

    @Test
    void adminExtensionDefaultsProvideZeroOrderAndEmptyContracts() {
        AdminExtension ext = new AdminExtension() {};
        assertEquals(0, ext.order());
        assertTrue(ext.contractResources().isEmpty());
    }

    @Test
    void outboxHandlerRegistrationIsUniquePerTopicAndPublishRequestsCopyPayload() {
        var context = new ExtensionContext();
        OutboxHandler orderCloseHandler = event -> Future.succeededFuture();
        context.registerOutboxHandler("mall.order.close", orderCloseHandler);
        assertSame(orderCloseHandler, context.outboxHandlers().get("mall.order.close"));
        assertEquals(Set.of("mall.order.close"), context.outboxHandlers().keySet());

        IllegalStateException duplicate = assertThrows(IllegalStateException.class,
                () -> context.registerOutboxHandler("mall.order.close", event -> Future.succeededFuture()));
        assertTrue(duplicate.getMessage().contains("mall.order.close"));

        assertThrows(IllegalArgumentException.class,
                () -> context.registerOutboxHandler(" ", event -> Future.succeededFuture()));

        JsonObject payload = new JsonObject().put("orderId", "1001");
        Instant before = Instant.now();
        OutboxPublishRequest delayed = OutboxPublishRequest.delayed(
                "mall.order.close", "order:1001", payload, Duration.ofMinutes(30), "trace-1");
        payload.put("orderId", "mutated");

        assertEquals("mall.order.close", delayed.topic());
        assertEquals("order:1001", delayed.bizKey());
        assertEquals("1001", delayed.payload().getString("orderId"));
        assertEquals(OutboxPublishRequest.DEFAULT_MAX_RETRIES, delayed.maxRetries());
        assertEquals("trace-1", delayed.traceId());
        assertFalse(delayed.availableAt().isBefore(before.plus(Duration.ofMinutes(29))));

        OutboxPublishRequest immediate = OutboxPublishRequest.immediate(
                "mall.order.paid", "order:1002", new JsonObject().put("paid", true));
        assertEquals(OutboxPublishRequest.DEFAULT_MAX_RETRIES, immediate.maxRetries());
        assertNull(immediate.availableAt());
        assertNull(immediate.traceId());

        // Non-ASCII and control characters must be rejected for ASCII columns.
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.订单.paid", "order:1003", new JsonObject()));
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.order.paid", "订单:1003", new JsonObject()));
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.order.paid", "order:1003", new JsonObject(), "trace-中文"));
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.order.paid\n", "order:1003", new JsonObject()));

        // maxRetries must be >= 1.
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.order.paid", "order:1004", new JsonObject(), 0, null));
        assertThrows(IllegalArgumentException.class, () -> OutboxPublishRequest.immediate(
                "mall.order.paid", "order:1004", new JsonObject(), -1, null));
        assertEquals(1, OutboxPublishRequest.immediate(
                "mall.order.paid", "order:1004", new JsonObject(), 1, null).maxRetries());
    }
}
