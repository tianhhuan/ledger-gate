package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.http.Contract;
import io.adminplatform.runtime.AppConfig;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

final class SystemModulesHttpTest {
    private static final String ROOT = "/api/v1";
    private static final String LEDGER_FLAG = "APP_LEDGER_EXTENSION_ENABLED";
    private static final String GATEWAY_FLAG = "APP_AI_GATEWAY_EXTENSION_ENABLED";
    private final Contract contract = new Contract();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();

    @Test void gatewayDisabledFiltersNavigationAndPermissionsButKeepsMenuAdministration(@TempDir Path artifacts)
            throws Exception {
        TestEnvironment.requireServices();
        try (var env = new TestEnvironment(artifacts)) {
            start(env, false);
            assertEquals(401, send(env, "GET", "/system/modules", null, null).statusCode());
            String token = login(env);
            var modules = modules(env, token);
            assertModule(modules, "core", true, true, null, List.of());
            assertModule(modules, "ledger", true, false, LEDGER_FLAG, List.of("core"));
            assertModule(modules, "ai-gateway", false, false, GATEWAY_FLAG, List.of("ledger"));
            assertModule(modules, "demo-note", false, false, "APP_DEMO_EXTENSION_ENABLED", List.of("core"));

            var navigation = ok(env, "getNavigation", "/menus/nav", token, null);
            var nodes = flatten(navigation.getJsonArray("items")).toList();
            assertTrue(nodes.stream().anyMatch(node -> "LedgerCenter".equals(node.getString("routeName"))));
            assertTrue(nodes.stream().noneMatch(node -> "AiGateway".equals(node.getString("routeName"))
                    || node.getString("path").startsWith("/gw/")));
            assertNoGatewayPermissions(navigation);
            assertNoGatewayPermissions(ok(env, "getCurrentUser", "/auth/me", token, null));

            await(env.setup.query("""
                    INSERT INTO sys_user (username,nickname,password_hash)
                    SELECT 'module-viewer','Module viewer',password_hash FROM sys_user WHERE username='admin'
                    """).execute());
            await(env.setup.query("""
                    INSERT INTO sys_role (code,name,data_scope) VALUES ('MODULE_VIEWER','Module viewer','SELF')
                    """).execute());
            await(env.setup.query("""
                    INSERT INTO sys_user_role (user_id,role_id) SELECT u.id,r.id FROM sys_user u CROSS JOIN sys_role r
                    WHERE u.username='module-viewer' AND r.code='MODULE_VIEWER'
                    """).execute());
            await(env.setup.query("""
                    INSERT INTO sys_role_menu (role_id,menu_id) SELECT r.id,m.id FROM sys_role r CROSS JOIN sys_menu m
                    WHERE r.code='MODULE_VIEWER' AND m.module_key IN ('ledger','ai-gateway')
                    """).execute());
            String viewer = login(env, "module-viewer");
            var viewerMe = ok(env, "getCurrentUser", "/auth/me", viewer, null);
            assertNoGatewayPermissions(viewerMe);
            assertTrue(viewerMe.getJsonArray("permissions").contains("ledger:account:read"));
            assertNoGatewayPermissions(ok(env, "getNavigation", "/menus/nav", viewer, null));

            var menuModules = new java.util.HashMap<String, String>();
            var keys = new java.util.HashSet<String>();
            long seen = 0;
            for (int page = 1; ; page++) {
                var result = ok(env, "listMenus", "/menus?pageSize=100&page=" + page, token, null);
                var items = result.getJsonArray("items");
                objects(items).forEach(menu -> {
                    String module = menu.getString("moduleKey");
                    assertNotNull(module, menu.encode());
                    keys.add(module);
                    if (menu.getString("routeName") != null) menuModules.put(menu.getString("routeName"), module);
                });
                seen += items.size();
                if (seen >= result.getLong("total")) break;
                assertFalse(items.isEmpty());
            }
            assertEquals(Set.of("core", "ledger", "ai-gateway"), keys);
            assertEquals("core", menuModules.get("Dashboard"));
            assertEquals("ledger", menuModules.get("LedgerCenter"));
            assertEquals("ai-gateway", menuModules.get("AiGateway"));
            assertEquals("ai-gateway", menuModules.get("GwDashboard"));

            var created = ok(env, "createMenu", "/menus", token, new JsonObject().put("type", "DIR")
                    .put("title", "Slice One").put("routeName", "SliceOne").put("path", "/slice-one"));
            assertEquals("core", created.getString("moduleKey"));
            var updated = ok(env, "updateMenu", "/menus/" + created.getString("id"), token,
                    new JsonObject().put("title", "Slice One Updated"));
            assertEquals("core", updated.getString("moduleKey"));
        }
    }

    @Test void gatewayEnabledPublishesItsMenuAndPermissions(@TempDir Path artifacts) throws Exception {
        TestEnvironment.requireServices();
        try (var env = new TestEnvironment(artifacts)) {
            start(env, true);
            String token = login(env);
            var modules = modules(env, token);
            assertModule(modules, "core", true, true, null, List.of());
            assertModule(modules, "ledger", true, false, LEDGER_FLAG, List.of("core"));
            assertModule(modules, "ai-gateway", true, false, GATEWAY_FLAG, List.of("ledger"));

            var navigation = ok(env, "getNavigation", "/menus/nav", token, null);
            var gateway = objects(navigation.getJsonArray("items"))
                    .filter(node -> "AiGateway".equals(node.getString("routeName"))).findFirst().orElseThrow();
            assertTrue(objects(gateway.getJsonArray("children"))
                    .anyMatch(node -> "GwDashboard".equals(node.getString("routeName"))));
            assertTrue(navigation.getJsonArray("permissions").stream().anyMatch(code -> code.toString().startsWith("gw:")));
        }
    }

    @Test void gatewayWithoutLedgerFailsBeforeExtensionCallbacks() {
        var config = AppConfig.from(Map.of(
                "MYSQL_HOST", "127.0.0.1", "MYSQL_DATABASE", "unused", "MYSQL_USER", "unused", "MYSQL_PASSWORD", "unused",
                "REDIS_URL", "redis://127.0.0.1:6379", "APP_JWT_SECRET", "unused".repeat(6), GATEWAY_FLAG, "true"));
        var lifecycle = new AdminExtension() {
            @Override public void registerServices(ExtensionContext context) { fail("registerServices was called"); }
            @Override public void initialize(ExtensionContext context) { fail("initialize was called"); }
        };
        var extensions = java.util.ServiceLoader.load(AdminExtension.class).stream()
                .map(java.util.ServiceLoader.Provider::get).collect(Collectors.toCollection(java.util.ArrayList::new));
        extensions.addFirst(lifecycle);
        var failure = assertThrows(IllegalStateException.class, () -> Main.start(config, extensions));
        assertEquals("Module 'ai-gateway' requires enabled module 'ledger'", failure.getMessage());
    }

    private static void start(TestEnvironment env, boolean gateway) throws Exception {
        env.provisionGateway();
        await(env.setup.query("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'").execute());
        env.application = await(Main.start(env.config(env.port, false, Map.of(LEDGER_FLAG, "true",
                GATEWAY_FLAG, Boolean.toString(gateway), "APP_AI_GATEWAY_EXTENSION_MASTER_KEY",
                TestEnvironment.randomGatewayMasterKey()))));
    }

    private String login(TestEnvironment env) throws Exception {
        return login(env, "admin");
    }

    private String login(TestEnvironment env, String username) throws Exception {
        return ok(env, "login", "/auth/login", null,
                new JsonObject().put("username", username).put("password", env.seedPassword)).getString("accessToken");
    }

    private static void assertNoGatewayPermissions(JsonObject response) {
        assertTrue(response.getJsonArray("permissions").stream().noneMatch(code -> code.toString().startsWith("gw:")));
    }

    private Map<String, JsonObject> modules(TestEnvironment env, String token) throws Exception {
        return objects(ok(env, "listSystemModules", "/system/modules", token, null).getJsonArray("items"))
                .collect(Collectors.toMap(module -> module.getString("key"), module -> module));
    }

    private static void assertModule(Map<String, JsonObject> modules, String key, boolean enabled, boolean builtin,
                                     String flag, List<String> dependencies) {
        var module = modules.get(key);
        assertNotNull(module, key);
        assertEquals(enabled, module.getBoolean("enabled"), key);
        assertEquals(builtin, module.getBoolean("builtin"), key);
        assertEquals(flag, module.getString("enableFlag"), key);
        assertEquals(new JsonArray(dependencies), module.getJsonArray("dependencies"), key);
    }

    private JsonObject ok(TestEnvironment env, String operation, String path, String token, JsonObject body) throws Exception {
        var definition = contract.operations().stream().filter(op -> op.id().equals(operation)).findFirst().orElseThrow();
        var response = send(env, definition.method().name(), path, token, body);
        assertEquals(definition.success(), response.statusCode(), response.body());
        var json = new JsonObject(response.body());
        if (operation.equals("listSystemModules")) contract.validateResponse(definition, json);
        return json;
    }

    private HttpResponse<String> send(TestEnvironment env, String method, String path, String token, JsonObject body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + ROOT + path))
                .timeout(Duration.ofSeconds(15));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Stream<JsonObject> objects(JsonArray array) {
        return array.stream().map(JsonObject.class::cast);
    }

    private static Stream<JsonObject> flatten(JsonArray array) {
        return objects(array).flatMap(node -> Stream.concat(Stream.of(node), flatten(node.getJsonArray("children"))));
    }
}
