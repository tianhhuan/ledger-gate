package io.adminplatform.runtime;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AppConfigTest {
    @Test
    void forwardsModuleSettingsAlongsideExtensionAndOutboxSettings() {
        AppConfig config = AppConfig.from(Map.ofEntries(
                Map.entry("MYSQL_HOST", "127.0.0.1"),
                Map.entry("MYSQL_DATABASE", "demo"),
                Map.entry("MYSQL_USER", "demo"),
                Map.entry("MYSQL_PASSWORD", "secret"),
                Map.entry("REDIS_URL", "redis://127.0.0.1:6379"),
                Map.entry("APP_JWT_SECRET", "0123456789abcdef0123456789abcdef"),
                Map.entry("APP_MALL_EXTENSION_ENABLED", "true"),
                Map.entry("APP_MALL_EXTENSION_BASE_URL", "https://mall.example"),
                Map.entry("OUTBOX_POLL_INTERVAL_MS", "250"),
                Map.entry("APP_MODULE_MALL_PAYMENT_TIMEOUT_MS", "5000"),
                Map.entry("APP_MODULE_TENANT_MODE", "SINGLE_MERCHANT"),
                Map.entry("UNRELATED_ENV_VAR", "ignored")));

        assertEquals(Set.of("APP_MALL_EXTENSION_ENABLED"), config.enabledExtensionFlags());
        assertEquals(Map.of(
                "APP_MALL_EXTENSION_BASE_URL", "https://mall.example",
                "OUTBOX_POLL_INTERVAL_MS", "250",
                "APP_MODULE_MALL_PAYMENT_TIMEOUT_MS", "5000",
                "APP_MODULE_TENANT_MODE", "SINGLE_MERCHANT"),
                config.extensionSettings());
    }
}
