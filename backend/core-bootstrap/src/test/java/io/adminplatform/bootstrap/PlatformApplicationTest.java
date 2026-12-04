package io.adminplatform.bootstrap;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.ModuleDescriptor;
import io.adminplatform.runtime.AppConfig;
import io.vertx.core.Future;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PlatformApplicationTest {
    @Test
    void doesNotIncludeBusinessExtensionsInCoreBootstrapClasspath() {
        for (String forbidden : List.of(
                "io.adminplatform.extension.demo.DemoNoteExtension",
                "io.adminplatform.extension.ledger.LedgerAdminExtension",
                "io.adminplatform.extension.gateway.AiGatewayExtension")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(forbidden), forbidden);
        }
    }

    @Test
    void resolvesExtensionsInOrderAndRejectsUnmetDependenciesBeforeCallbacks() throws Exception {
        var trace = new ArrayList<String>();
        AdminExtension second = new AdminExtension() {
            @Override public int order() { return 10; }
            @Override public void initialize(ExtensionContext context) { trace.add("second"); }
            @Override public Future<Void> stop() { trace.add("stop-second"); return Future.succeededFuture(); }
        };
        AdminExtension first = new AdminExtension() {
            @Override public int order() { return -5; }
            @Override public void initialize(ExtensionContext context) { trace.add("first"); }
            @Override public Future<Void> stop() { trace.add("stop-first"); return Future.succeededFuture(); }
        };
        List<AdminExtension> resolved = PlatformApplication.resolveExtensions(Set.of(), List.of(second, first));
        assertEquals(List.of(first, second), resolved);
        PlatformApplication.stopExtensions(resolved).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("stop-second", "stop-first"), trace);

        AppConfig config = AppConfig.from(Map.of(
                "MYSQL_HOST", "127.0.0.1",
                "MYSQL_DATABASE", "unused",
                "MYSQL_USER", "unused",
                "MYSQL_PASSWORD", "unused",
                "REDIS_URL", "redis://127.0.0.1:6379",
                "APP_JWT_SECRET", "0123456789abcdef0123456789abcdef",
                "APP_DEMO_BIZ_EXTENSION_ENABLED", "true"));
        AdminExtension dependent = new AdminExtension() {
            @Override public ModuleDescriptor descriptor() {
                return new ModuleDescriptor("demo-biz", "Demo Biz", "1.0.0", "", List.of("missing-dep"));
            }
            @Override public String enableFlag() { return "APP_DEMO_BIZ_EXTENSION_ENABLED"; }
            @Override public void registerServices(ExtensionContext context) { fail("registerServices should not run"); }
        };
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PlatformApplication.start(config, List.of(dependent)));
        assertTrue(failure.getMessage().contains("missing-dep"));
    }
}
