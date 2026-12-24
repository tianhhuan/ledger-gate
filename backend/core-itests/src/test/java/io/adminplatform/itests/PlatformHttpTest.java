package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.app.Main;
import io.adminplatform.http.Contract;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class PlatformHttpTest {
    private static final String ROOT = "/api/v1";
    private static final String USER_PASSWORD = "Testing@12345";
    @TempDir static Path artifacts;
    private final Contract contract = new Contract();
    private final Set<String> covered = new HashSet<>();
    private final Map<String, String> successfulAudit = new java.util.LinkedHashMap<>();
    private final Map<String, Contract.Operation> operations = contract.operations().stream().filter(op -> !op.extension())
            .collect(Collectors.toMap(Contract.Operation::id, operation -> operation));
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private TestEnvironment env;
    private String access;
    private String adminSession;
    private final AtomicInteger extensionEvents = new AtomicInteger();

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provision();
        AdminExtension extension = new AdminExtension() {
            @Override public void registerRootRoutes(io.vertx.ext.web.Router rootRouter,
                                                     io.adminplatform.api.ExtensionContext context) {
                rootRouter.get("/v1/it/ping").handler(ctx -> ctx.json(object("alive", true)));
            }
            @Override public Set<String> permissions() { return Set.of("sys:extension:read"); }
            @Override public List<Route> routes() {
                return List.of(new Route(HttpMethod.GET, "/api/v1/extensions/it/ping", "sys:extension:read",
                        ctx -> ctx.json(object("alive", true))));
            }
            @Override public List<io.vertx.core.Handler<JsonObject>> listeners() {
                return List.of(event -> extensionEvents.incrementAndGet());
            }
        };
        env.application = await(Main.start(env.config(env.port, false), List.of(extension)));
    }

    @AfterAll void stop() throws Exception { if (env != null) env.close(); }

    @Test @Order(1) void probesRejectMissingAndBehindMigrations() throws Exception {
        var rootRoute = getFrom(env.port, "/v1/it/ping", null);
        assertStatus(200, rootRoute);
        assertTrue(json(rootRoute).getBoolean("alive"));
        assertEquals("UP", json(ok("liveness", "/health/live")).getString("status"));
        assertEquals("UP", json(ok("readiness", "/health/ready")).getString("status"));
        var previous = TestEnvironment.await(env.setup.query("SELECT checksum FROM schema_migrations WHERE version='V002'").execute())
                .iterator().next().getString("checksum");
        await(env.setup.query("DELETE FROM schema_migrations WHERE version='V002'").execute());
        try {
            var response = call("GET", "/health/ready", null, null);
            assertEquals(503, response.statusCode(), response.body());
            assertTrue(json(response).getString("message").contains("V002"));
            assertStatus(503, call("GET", ROOT + "/configs/public", null, null));
        } finally {
            await(env.setup.query("INSERT INTO schema_migrations(version,description,checksum) VALUES ('V002','seed_core','" + previous + "')").execute());
        }
        await(env.setup.query("UPDATE schema_migrations SET version='V099' WHERE version='V014'").execute());
        try {
            var response = call("GET", "/health/ready", null, null);
            assertStatus(503, response);
            assertTrue(json(response).getString("message").contains("V014"));
        } finally {
            await(env.setup.query("UPDATE schema_migrations SET version='V014' WHERE version='V099'").execute());
        }
        await(env.setup.query("RENAME TABLE schema_migrations TO saved_migrations").execute());
        try {
            var response = call("GET", "/health/ready", null, null);
            assertStatus(503, response);
            assertTrue(json(response).getString("message").contains("schema_migrations"));
        } finally {
            await(env.setup.query("RENAME TABLE saved_migrations TO schema_migrations").execute());
        }
        ok("readiness", "/health/ready");
    }

    @Test @Order(2) void captchaLoginRefreshAndSessionLifecycle() throws Exception {
        JsonObject captcha = json(ok("getCaptcha", ROOT + "/auth/captcha"));
        assertTrue(captcha.getBoolean("enabled"));
        assertTrue(captcha.getString("imageDataUrl").startsWith("data:image/png;base64,"));
        String captchaKey = env.prefix + "captcha:" + captcha.getString("captchaId");
        assertNotNull(await(env.redis.send(Request.cmd(Command.GET).arg(captchaKey))));
        var challenge = object("username", "admin", "password", env.seedPassword, "captchaId", captcha.getString("captchaId"),
                "captchaCode", "invalid");
        assertStatus(401, call("POST", ROOT + "/auth/login", challenge, null));
        assertNull(await(env.redis.send(Request.cmd(Command.GET).arg(captchaKey))));
        assertStatus(401, call("POST", ROOT + "/auth/login", challenge, null));
        assertStatus(400, call("POST", ROOT + "/auth/login", object("username", "admin", "password", env.seedPassword), null));
        for (int i = 0; i < 10; i++) assertStatus(400, call("POST", ROOT + "/auth/login",
                object("username", "missing", "password", env.seedPassword), null));
        assertStatus(429, call("POST", ROOT + "/auth/login", object("username", "missing", "password", env.seedPassword), null));

        String challengeId = json(ok("getCaptcha", ROOT + "/auth/captcha")).getString("captchaId");
        String knownKey = env.prefix + "captcha:" + challengeId;
        String knownCode = "142857";
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((challengeId + ":" + knownCode).getBytes(StandardCharsets.UTF_8)));
        await(env.redis.send(Request.cmd(Command.SET).arg(knownKey).arg(digest).arg("KEEPTTL")));
        JsonObject login = json(ok("login", ROOT + "/auth/login", object("username", "admin", "password", env.seedPassword,
                "captchaId", challengeId, "captchaCode", knownCode), null));
        assertNull(await(env.redis.send(Request.cmd(Command.GET).arg(knownKey))));
        access = login.getString("accessToken");
        adminSession = login.getString("sessionId");
        ok("updateAdminConfig", ROOT + "/configs/auth.captcha.enabled", object("configValue", "false"));
        assertFalse(json(ok("getCaptcha", ROOT + "/auth/captcha")).getBoolean("enabled"));
        assertEquals(35, json(ok("getCurrentUser", ROOT + "/auth/me")).getJsonArray("permissions").size());
        var modules = json(ok("listSystemModules", ROOT + "/system/modules")).getJsonArray("items");
        assertEquals("core", modules.getJsonObject(0).getString("key"));
        assertStatus(401, call("GET", ROOT + "/auth/me?token=" + access, null, null));
        assertStatus(401, call("GET", ROOT + "/auth/me", null, login.getString("refreshToken")));
        assertStatus(200, call("GET", ROOT + "/extensions/it/ping", null, access));

        var refreshBody = object("refreshToken", login.getString("refreshToken"));
        var first = sendAsync("POST", ROOT + "/auth/refresh", refreshBody, null);
        var second = sendAsync("POST", ROOT + "/auth/refresh", refreshBody, null);
        var responses = List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(201, 401), responses.stream().map(HttpResponse::statusCode).sorted().toList(), responses.stream().filter(r -> r.statusCode() != 201).map(HttpResponse::body).toList().toString());
        var rotated = responses.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow();
        check("refreshTokens", rotated);
        var refreshed = json(rotated);
        assertEquals(adminSession, refreshed.getString("sessionId"));
        assertNotEquals(login.getString("refreshToken"), refreshed.getString("refreshToken"));
        access = refreshed.getString("accessToken");
        assertStatus(401, call("POST", ROOT + "/auth/refresh", refreshBody, null));
        JsonObject disposable = login("admin", env.seedPassword);
        assertTrue(json(ok("logout", ROOT + "/auth/logout", null, disposable.getString("accessToken"))).getBoolean("revoked"));
        assertStatus(401, call("GET", ROOT + "/auth/me", null, disposable.getString("accessToken")));
        var victim = login("admin", env.seedPassword);
        var sessions = json(ok("listOnlineSessions", ROOT + "/monitor/sessions?page=1&pageSize=1&sort=-createdAt"));
        assertEquals(2, sessions.getLong("total"));
        assertEquals(1, sessions.getJsonArray("items").size());
        var kicked = ok("revokeOnlineSession", ROOT + "/monitor/sessions/" + victim.getString("sessionId"));
        assertStatus(401, call("GET", ROOT + "/auth/me", null, victim.getString("accessToken")));
        assertStatus(404, call("DELETE", ROOT + "/monitor/sessions/" + victim.getString("sessionId"), null, access));
        assertStatus(401, call("POST", ROOT + "/auth/refresh", object("refreshToken", victim.getString("refreshToken")), null));
        exactlyOneAudit(kicked.headers().firstValue("X-Request-Id").orElseThrow(), "revokeOnlineSession");
    }

    @Test @Order(3) void crudContractAvatarAndAudit() throws Exception {
        assertNotNull(access);
        var profile = json(ok("updateProfile", ROOT + "/profile", object("nickname", "Phase 2")));
        assertEquals("Phase 2", profile.getString("nickname"));
        var invalid = call("PATCH", ROOT + "/profile", object("unrecognized", "bad"), access);
        assertStatus(400, invalid);
        assertEquals("unrecognized", json(invalid).getJsonArray("fieldErrors").getJsonObject(0).getString("field"));
        avatar();
        var summary = json(ok("getDashboardSummary", ROOT + "/dashboard/summary"));
        assertTrue(summary.getLong("userCount") >= 1);
        assertTrue(summary.getLong("enabledUserCount") >= 1);
        var activity = json(ok("getDashboardActivity", ROOT + "/dashboard/activity"));
        assertEquals("UTC", activity.getString("timeZone"));
        assertEquals(7, activity.getJsonArray("buckets").size());
        assertTrue(activity.getJsonArray("recent").size() <= 5);
        var navigation = json(ok("getNavigation", ROOT + "/menus/nav"));
        assertFalse(navigation.encode().contains("Layout"));
        assertFalse(navigation.encode().contains("ParentView"));
        assertEquals(35, navigation.getJsonArray("permissions").size());
        assertFalse(json(ok("listUsers", ROOT + "/users")).getJsonArray("items").isEmpty());
        assertStatus(400, call("GET", ROOT + "/users?sort=passwordHash", null, access));
        assertStatus(400, call("GET", ROOT + "/users/18446744073709551616", null, access));
        assertStatus(404, call("GET", ROOT + "/users/18446744073709551615", null, access));

        var dept = ok("createDept", ROOT + "/depts", object("name", "Disposable Dept"));
        String deptId = id(dept);
        var child = id(ok("createDept", ROOT + "/depts", object("name", "Disposable Child", "parentId", deptId)));
        ok("listDepts", ROOT + "/depts?keyword=Disposable");
        ok("getDeptTree", ROOT + "/depts/tree");
        ok("getDept", ROOT + "/depts/" + deptId);
        ok("replaceDept", ROOT + "/depts/" + deptId, object("parentId", null, "name", "Changed Dept", "sort", 8, "enabled", true));
        ok("updateDept", ROOT + "/depts/" + deptId, object("sort", 11));
        assertStatus(409, call("PATCH", ROOT + "/depts/" + deptId, object("parentId", child), access));
        assertStatus(409, call("DELETE", ROOT + "/depts/" + deptId, null, access));

        String role = id(ok("createRole", ROOT + "/roles", object("code", "TEMP_ROLE", "name", "Temporary", "level", 189)));
        ok("listRoles", ROOT + "/roles?page=1&pageSize=1&sort=-level");
        ok("listRoleOptions", ROOT + "/roles/options");
        ok("getRole", ROOT + "/roles/" + role);
        ok("replaceRole", ROOT + "/roles/" + role,
                object("code", "TEMP_ROLE", "name", "Renamed", "level", 190, "dataScope", "CUSTOM",
                        "description", null, "deptIds", new JsonArray().add(deptId)));
        ok("updateRole", ROOT + "/roles/" + role, object("description", "Temporary role"));
        ok("assignRoleMenus", ROOT + "/roles/" + role + "/menus", object("menuIds", new JsonArray()));
        assertStatus(400, call("PATCH", ROOT + "/roles/" + role, object("deptIds", new JsonArray()), access));

        String user = createUser("phase_two", deptId, role);
        ok("getUser", ROOT + "/users/" + user);
        ok("replaceUser", ROOT + "/users/" + user, object("deptId", null, "nickname", "Phase Two", "email", null,
                "phone", null, "gender", "UNKNOWN", "roleIds", new JsonArray().add(role)));
        ok("updateUser", ROOT + "/users/" + user, object("email", "phase-two@example.test"));
        var userLogin = login("phase_two", USER_PASSWORD);
        ok("setUserStatus", ROOT + "/users/" + user + "/status", object("enabled", false));
        assertStatus(401, call("GET", ROOT + "/auth/me", null, userLogin.getString("accessToken")));
        ok("setUserStatus", ROOT + "/users/" + user + "/status", object("enabled", true));
        ok("resetUserPassword", ROOT + "/users/" + user + "/reset-password", object("newPassword", "Changed@12345"));
        var changedLogin = login("phase_two", "Changed@12345");
        ok("changePassword", ROOT + "/profile/password",
                object("currentPassword", "Changed@12345", "newPassword", USER_PASSWORD), changedLogin.getString("accessToken"));
        assertStatus(401, call("GET", ROOT + "/auth/me", null, changedLogin.getString("accessToken")));
        ok("deleteUser", ROOT + "/users/" + user);
        assertEquals("1", env.sqlString("SELECT COUNT(*) FROM sys_user_tombstone WHERE user_id=" + user));
        String user2 = createUser("phase_b1", null);
        String user3 = createUser("phase_b2", null);
        assertStatus(404, call("POST", ROOT + "/users/batch-delete", object("ids", new JsonArray().add(user2).add("99999")), access));
        ok("getUser", ROOT + "/users/" + user2);
        ok("batchDeleteUsers", ROOT + "/users/batch-delete", object("ids", new JsonArray().add(user2).add(user3)));

        String menu = id(ok("createMenu", ROOT + "/menus", object("type", "DIR", "title", "IT Menu",
                "routeName", "ItMenu", "path", "/it-menu")));
        ok("getMenu", ROOT + "/menus/" + menu);
        ok("getMenuTree", ROOT + "/menus/tree");
        ok("listMenus", ROOT + "/menus?keyword=IT");
        ok("replaceMenu", ROOT + "/menus/" + menu, object("parentId", null, "type", "PAGE", "title", "IT Page",
                "routeName", "ItMenu", "path", "/it-menu", "componentKey", "it/page", "icon", null,
                "permission", null, "visible", true, "keepAlive", false, "sort", 0, "enabled", true));
        ok("updateMenu", ROOT + "/menus/" + menu, object("keepAlive", true));
        assertStatus(400, call("PATCH", ROOT + "/menus/" + menu, object("type", "BUTTON"), access));
        ok("deleteMenu", ROOT + "/menus/" + menu);

        var created = ok("createDict", ROOT + "/dicts", object("code", "it_dict", "name", "Integration Dict"));
        String dict = id(created);
        ok("getDictByCode", ROOT + "/dicts/by-code/it_dict");
        ok("listDicts", ROOT + "/dicts?page=1&enabled=true");
        ok("getDict", ROOT + "/dicts/" + dict);
        ok("replaceDict", ROOT + "/dicts/" + dict,
                object("code", "it_dict", "name", "Integration Dict", "description", "value", "enabled", true));
        ok("updateDict", ROOT + "/dicts/" + dict, object("description", null));
        String item = id(ok("createDictItem", ROOT + "/dicts/" + dict + "/items", object("label", "A", "value", "a")));
        ok("listDictItems", ROOT + "/dicts/" + dict + "/items");
        ok("getDictItem", ROOT + "/dicts/" + dict + "/items/" + item);
        ok("replaceDictItem", ROOT + "/dicts/" + dict + "/items/" + item,
                object("label", "B", "value", "b", "colorTag", null, "sort", 9, "enabled", true));
        ok("updateDictItem", ROOT + "/dicts/" + dict + "/items/" + item, object("colorTag", "neutral"));
        ok("deleteDictItem", ROOT + "/dicts/" + dict + "/items/" + item);
        ok("deleteDict", ROOT + "/dicts/" + dict);

        ok("listPublicConfigs", ROOT + "/configs/public");
        ok("listAdminConfigs", ROOT + "/configs?isPublic=true");
        ok("updateAdminConfig", ROOT + "/configs/site.name", object("configValue", "Integration Platform"));
        assertStatus(400, call("PUT", ROOT + "/configs/auth.captcha.enabled", object("configValue", "not-bool"), access));
        ok("deleteRole", ROOT + "/roles/" + role);
        ok("deleteDept", ROOT + "/depts/" + child);
        ok("deleteDept", ROOT + "/depts/" + deptId);
        exactlyOneAudit(created.headers().firstValue("X-Request-Id").orElseThrow(), "createDict");
        ok("listAuditLogs", ROOT + "/audit-logs?status=SUCCESS&sort=-createdAt");
        JsonObject own = json(ok("listMyAuditLogs", ROOT + "/profile/audit-logs?keyword=createDict"));
        assertTrue(own.getLong("total") >= 1);
        assertTrue(extensionEvents.get() > 0);
    }

    @Test @Order(4) void dataScopeHierarchyAndCrossRuntimeInvalidation() throws Exception {
        String deptA = id(ok("createDept", ROOT + "/depts", object("name", "Scope A")));
        String deptB = id(ok("createDept", ROOT + "/depts", object("name", "Scope B")));
        String nested = id(ok("createDept", ROOT + "/depts", object("name", "Scope Child", "parentId", deptA)));
        String deptPeer = createUser("scope_peer", deptA);
        String outsider = createUser("scope_other", deptB);
        String nestedUser = createUser("scope_nested", nested);
        String role = id(ok("createRole", ROOT + "/roles", object("code", "SCOPE_IT", "name", "Scope IT",
                "level", 100, "dataScope", "SELF")));
        List<String> permissions = new ArrayList<>();
        for (String code : List.of("sys:user:read", "sys:role:create", "sys:role:read", "sys:role:assign-menus", "sys:dashboard:read")) {
            permissions.add(env.sqlString("SELECT id FROM sys_menu WHERE permission='" + code + "'"));
        }
        ok("assignRoleMenus", ROOT + "/roles/" + role + "/menus", object("menuIds", new JsonArray(permissions)));
        String operator = createUser("scope_operator", deptA, role);
        String token = login("scope_operator", USER_PASSWORD).getString("accessToken");
        assertEquals(Set.of(operator), visibleUsers(token, env.port));
        assertEquals(1, json(call("GET", ROOT + "/dashboard/summary", null, token)).getLong("userCount"));

        int otherPort;
        try (var socket = new ServerSocket(0)) { otherPort = socket.getLocalPort(); }
        var other = await(Main.start(env.config(otherPort, false), List.of()));
        try {
            assertEquals(Set.of(operator), visibleUsers(token, otherPort));
            ok("updateRole", ROOT + "/roles/" + role, object("dataScope", "DEPT"));
            assertEquals(Set.of(operator, deptPeer), visibleUsers(token, otherPort));
            ok("updateRole", ROOT + "/roles/" + role,
                    object("dataScope", "CUSTOM", "deptIds", new JsonArray().add(deptA)));
            assertEquals(Set.of(operator, deptPeer, nestedUser), visibleUsers(token, otherPort));
            ok("updateDept", ROOT + "/depts/" + nested, object("parentId", deptB));
            assertEquals(Set.of(operator, deptPeer), visibleUsers(token, otherPort));
            ok("updateRole", ROOT + "/roles/" + role, object("dataScope", "ALL", "deptIds", new JsonArray()));
            assertTrue(visibleUsers(token, otherPort).containsAll(Set.of(operator, deptPeer, outsider, nestedUser)));
            assertStatus(403, call("POST", ROOT + "/roles", object("code", "ELEVATE", "name", "Elevate", "level", 99), token));
            String lowerRole = id(ok("createRole", ROOT + "/roles", object("code", "SCOPE_SUB", "name", "Lower", "level", 101)));
            String unauthorizedMenu = env.sqlString("SELECT id FROM sys_menu WHERE permission='sys:user:delete'");
            assertStatus(403, call("PUT", ROOT + "/roles/" + lowerRole + "/menus",
                    object("menuIds", new JsonArray().add(unauthorizedMenu)), token));
            String userRead = permissions.getFirst();
            ok("updateMenu", ROOT + "/menus/" + userRead, object("enabled", false));
            assertStatus(403, http.send(request(otherPort, "GET", ROOT + "/users", null, token, null), HttpResponse.BodyHandlers.ofString()));
            ok("updateMenu", ROOT + "/menus/" + userRead, object("enabled", true));
            assertTrue(visibleUsers(token, otherPort).contains(operator));
            ok("assignRoleMenus", ROOT + "/roles/" + role + "/menus", object("menuIds", new JsonArray()));
            assertStatus(403, http.send(request(otherPort, "GET", ROOT + "/users", null, token, null), HttpResponse.BodyHandlers.ofString()));
        } finally { await(other.close()); }
    }

    @Test @Order(5) void sseOneTimeTicketHeartbeatAndRevocation() throws Exception {
        String path = ROOT + "/monitor/events";
        ok("listMonitorEvents", path);
        assertStatus(400, call("GET", path + "/stream", null, access));
        var expired = json(ok("issueEventTicket", path + "/ticket"));
        assertEquals(30, expired.getInteger("expiresIn"));
        String key = env.prefix + "ticket:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(expired.getString("ticket").getBytes(StandardCharsets.UTF_8)));
        long actualTtl = await(env.redis.send(Request.cmd(Command.PTTL).arg(key))).toLong();
        assertTrue(actualTtl > 25_000 && actualTtl <= 30_000, "Ticket TTL " + actualTtl);
        await(env.redis.send(Request.cmd(Command.PEXPIRE).arg(key).arg(1)));
        Thread.sleep(25);
        assertStatus(401, call("GET", path + "/stream?ticket=" + expired.getString("ticket"), null, null));

        var streamAccount = login("admin", env.seedPassword);
        String streamAccess = streamAccount.getString("accessToken");
        String ticket = json(ok("issueEventTicket", path + "/ticket", null, streamAccess)).getString("ticket");
        String streamUrl = path + "/stream?ticket=" + ticket;
        var stream = http.send(request(env.port, "GET", streamUrl, null, null, null), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, stream.statusCode());
        assertEquals("text/event-stream", stream.headers().firstValue("Content-Type").orElseThrow());
        covered.add("streamMonitorEvents");
        try (var read = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
            assertEquals(": connected", line(read));
            assertEquals("", line(read));
            assertStatus(401, call("GET", streamUrl, null, null));
            assertEquals(": heartbeat", line(read));
            assertEquals("", line(read));
            ok("updateAdminConfig", ROOT + "/configs/site.name", object("configValue", "SSE event"));
            String first = line(read);
            while (first != null && (first.isBlank() || first.startsWith(":"))) first = line(read);
            assertNotNull(first);
            assertTrue(first.startsWith("event: "), first);
            String id = line(read).substring(4);
            var event = new JsonObject(line(read).substring(6));
            assertEquals(id, event.getString("id"));
            assertEquals(first.substring(7), event.getString("type"));
            ok("revokeOnlineSession", ROOT + "/monitor/sessions/" + streamAccount.getString("sessionId"));
            String next;
            do { next = line(read); } while (next != null);
        }
        String disconnected = json(ok("issueEventTicket", path + "/ticket")).getString("ticket");
        var response = http.send(request(env.port, "GET", path + "/stream?ticket=" + disconnected, null, null, null),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        response.body().close();
        assertStatus(401, call("GET", path + "/stream?ticket=" + disconnected, null, null));

        // With only one subscriber slot, a replacement can receive frames only after cleanup.
        String nextTicket = json(ok("issueEventTicket", path + "/ticket")).getString("ticket");
        var replacement = http.send(request(env.port, "GET", path + "/stream?ticket=" + nextTicket, null, null, null),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, replacement.statusCode());
        try (var reader = new BufferedReader(new InputStreamReader(replacement.body(), StandardCharsets.UTF_8))) {
            assertEquals(": connected", line(reader));
            String frame;
            do { frame = line(reader); } while (frame != null && !frame.equals(": heartbeat"));
            assertEquals(": heartbeat", frame);
        }
    }

    @Test @Order(6) void startupGateAndSingleSessionMode() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        await(env.setup.query("UPDATE schema_migrations SET version='V000' WHERE version='V002'").execute());
        Main.Running isolated = null;
        try {
            isolated = await(Main.start(env.config(port, true), List.of()));
            assertStatus(503, http.send(request(port, "GET", "/health/ready", null, null, null), HttpResponse.BodyHandlers.ofString()));
        } finally {
            try {
                if (isolated != null) await(isolated.close());
            } finally {
                await(env.setup.query("UPDATE schema_migrations SET version='V002' WHERE version='V000'").execute());
            }
        }
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        var single = await(Main.start(env.config(port, true), List.of()));
        try {
            var first = json(ok("login", ROOT + "/auth/login", object("username", "admin", "password", env.seedPassword), null, port));
            var second = json(ok("login", ROOT + "/auth/login", object("username", "admin", "password", env.seedPassword), null, port));
            assertStatus(401, http.send(request(port, "GET", ROOT + "/auth/me", null, first.getString("accessToken"), null),
                    HttpResponse.BodyHandlers.ofString()));
            assertStatus(200, http.send(request(port, "GET", ROOT + "/auth/me", null, second.getString("accessToken"), null),
                    HttpResponse.BodyHandlers.ofString()));
        } finally { await(single.close()); }
    }

    @Test @Order(7) void everyContractOperationHadAnHttpSuccessAndEveryWriteHasOneAuditRow() throws Exception {
        var missing = new java.util.TreeSet<>(operations.keySet());
        missing.removeAll(covered);
        assertTrue(missing.isEmpty(), missing.toString());

        Map<String, Integer> counts = Map.of();
        for (int attempt = 0; attempt < 30; attempt++) {
            var iterator = await(env.setup.query("""
                    SELECT request_id, action, COUNT(*) AS total FROM sys_audit_log
                    WHERE status='SUCCESS' GROUP BY request_id, action
                    """).execute()).iterator();
            var found = new java.util.HashMap<String, Integer>();
            iterator.forEachRemaining(row -> found.put(row.getString("request_id") + ":" + row.getString("action"),
                    row.getInteger("total")));
            counts = found;
            if (successfulAudit.entrySet().stream().allMatch(entry -> found.containsKey(entry.getKey() + ":" + entry.getValue())))
                break;
            Thread.sleep(25);
        }
        for (var audit : successfulAudit.entrySet())
            assertEquals(1, counts.getOrDefault(audit.getKey() + ":" + audit.getValue(), 0), audit.getValue());
    }

    @Test @Order(8) void demoNoteIsOptInAndRequiresPermission() throws Exception {
        String path = ROOT + "/extensions/demo-note";
        String admin = login("admin", env.seedPassword).getString("accessToken");
        await(env.setup.query("""
                INSERT INTO sys_user (dept_id, username, nickname, password_hash)
                SELECT dept_id, 'demo_no_permission', 'Demo user', password_hash
                FROM sys_user WHERE username='admin'
                """).execute());
        String operator = login("demo_no_permission", env.seedPassword).getString("accessToken");
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }

        var disabled = await(Main.start(env.config(port, false)));
        try {
            assertStatus(404, getFrom(port, path, admin));
        } finally {
            await(disabled.close());
        }

        var enabled = await(Main.start(env.config(port, false, Map.of("APP_DEMO_EXTENSION_ENABLED", "true"))));
        try {
            assertStatus(401, getFrom(port, path, null));
            assertStatus(403, getFrom(port, path, operator));
            var note = getFrom(port, path, admin);
            assertStatus(200, note);
            assertEquals("示例便签", json(note).getString("title"));
            assertFalse(json(note).getString("content").isBlank());
            exactlyOneAudit(note.headers().firstValue("X-Request-Id").orElseThrow(), "readDemoNote");
            var events = getFrom(port, ROOT + "/monitor/events?type=demo.readdemonote", admin);
            assertStatus(200, events);
            assertEquals("demo.readdemonote", json(events).getJsonArray("items").getJsonObject(0).getString("type"));
        } finally {
            await(enabled.close());
        }
    }

    private HttpResponse<String> getFrom(int port, String path, String token) throws Exception {
        return http.send(request(port, "GET", path, null, token, null), HttpResponse.BodyHandlers.ofString());
    }

    @Test @Order(9) void listFiltersArePushedToServerWithoutChangingScope() throws Exception {
        clearLoginLimits();
        access = login("admin", env.seedPassword).getString("accessToken");
        String before = "filter_boundary_a";
        String boundary = "filter_boundary_b";
        String after = "filter_boundary_c";
        String a = createUser(before, null);
        String b = createUser(boundary, null);
        String c = createUser(after, null);
        String dept = id(ok("createDept", ROOT + "/depts", object("name", "Filter Dept")));
        String inDept = createUser("filter_boundary_dept", dept);
        String scopeRole = id(ok("createRole", ROOT + "/roles", object("code", "FILTER_SELF", "name", "Filter Self",
                "level", 199, "dataScope", "SELF")));
        String userRead = env.sqlString("SELECT id FROM sys_menu WHERE permission='sys:user:read'");
        ok("assignRoleMenus", ROOT + "/roles/" + scopeRole + "/menus", object("menuIds", new JsonArray().add(userRead)));
        String self = createUser("filter_scope_self", null, scopeRole);

        setCreatedAt(a, LocalDateTime.of(2030, 1, 1, 0, 0));
        setCreatedAt(b, LocalDateTime.of(2030, 2, 1, 0, 0));
        setCreatedAt(c, LocalDateTime.of(2030, 3, 1, 0, 0));
        setCreatedAt(inDept, LocalDateTime.of(2030, 4, 1, 0, 0));
        setCreatedAt(self, LocalDateTime.of(2030, 4, 15, 0, 0));

        String range = "from=2030-01-01T00:00:00.000Z&to=2030-03-01T00:00:00.000Z";
        var halfOpen = json(ok("listUsers", ROOT + "/users?" + range + "&pageSize=100&sort=createdAt"));
        assertEquals(2, halfOpen.getLong("total"));
        assertEquals(List.of(a, b), halfOpen.getJsonArray("items").stream().map(JsonObject.class::cast)
                .map(row -> row.getString("id")).toList());

        String smallPages = "from=2030-01-01T00:00:00.000Z&to=2030-03-01T00:00:00.000Z&sort=createdAt&pageSize=1";
        var firstPage = json(ok("listUsers", ROOT + "/users?" + smallPages + "&page=1"));
        assertEquals(2, firstPage.getLong("total"));
        assertEquals(1, firstPage.getJsonArray("items").size());
        assertEquals(a, firstPage.getJsonArray("items").getJsonObject(0).getString("id"));
        var secondPage = json(ok("listUsers", ROOT + "/users?" + smallPages + "&page=2"));
        assertEquals(2, secondPage.getLong("total"));
        assertEquals(1, secondPage.getJsonArray("items").size());
        assertEquals(b, secondPage.getJsonArray("items").getJsonObject(0).getString("id"));
        var beyond = json(ok("listUsers", ROOT + "/users?" + smallPages + "&page=9"));
        assertEquals(2, beyond.getLong("total"));
        assertTrue(beyond.getJsonArray("items").isEmpty());

        var emptyRange = json(ok("listUsers", ROOT + "/users?from=2030-01-01T00:00:00.000Z&to=2030-01-01T00:00:00.000Z"));
        assertEquals(0, emptyRange.getLong("total"));
        var utcShift = json(ok("listUsers", ROOT + "/users?from=2030-01-01T08:00:00.000Z&to=2030-05-01T00:00:00.000Z&pageSize=100"));
        assertEquals(4, utcShift.getLong("total"));

        var keyword = json(ok("listUsers", ROOT + "/users?from=2030-01-01T00:00:00.000Z&to=2030-05-01T00:00:00.000Z&keyword=filter_boundary_b"));
        assertEquals(1, keyword.getLong("total"));
        assertEquals(b, keyword.getJsonArray("items").getJsonObject(0).getString("id"));
        var department = json(ok("listUsers", ROOT + "/users?deptId=" + dept + "&from=2030-01-01T00:00:00.000Z&to=2030-05-01T00:00:00.000Z"));
        assertEquals(1, department.getLong("total"));
        assertEquals(inDept, department.getJsonArray("items").getJsonObject(0).getString("id"));

        ok("setUserStatus", ROOT + "/users/" + b + "/status", object("enabled", false));
        var disabled = json(ok("listUsers", ROOT + "/users?enabled=false&from=2030-01-01T00:00:00.000Z&to=2030-05-01T00:00:00.000Z"));
        assertEquals(1, disabled.getLong("total"));
        assertEquals(b, disabled.getJsonArray("items").getJsonObject(0).getString("id"));
        ok("setUserStatus", ROOT + "/users/" + b + "/status", object("enabled", true));

        clearLoginLimits();
        String selfToken = login("filter_scope_self", USER_PASSWORD).getString("accessToken");
        var selfPage = json(ok("listUsers", ROOT + "/users?from=2030-01-01T00:00:00.000Z&to=2030-05-01T00:00:00.000Z", null, selfToken));
        assertEquals(1, selfPage.getLong("total"));
        assertEquals(self, selfPage.getJsonArray("items").getJsonObject(0).getString("id"));

        String deptPeer = createUser("filter_scope_dept", dept, scopeRole);
        setCreatedAt(deptPeer, LocalDateTime.of(2030, 4, 20, 0, 0));
        String childDept = id(ok("createDept", ROOT + "/depts",
                object("name", "Filter Child", "parentId", dept)));
        String childUser = createUser("filter_scope_child", childDept);
        setCreatedAt(childUser, LocalDateTime.of(2030, 4, 25, 0, 0));
        clearLoginLimits();
        String deptToken = login("filter_scope_dept", USER_PASSWORD).getString("accessToken");
        String wideRange = "from=2030-01-01T00:00:00.000Z&to=2030-05-01T00:00:00.000Z&pageSize=100";
        ok("updateRole", ROOT + "/roles/" + scopeRole, object("dataScope", "DEPT"));
        var deptPage = json(ok("listUsers", ROOT + "/users?" + wideRange, null, deptToken));
        assertEquals(2, deptPage.getLong("total"));
        assertEquals(Set.of(inDept, deptPeer), deptPage.getJsonArray("items").stream()
                .map(JsonObject.class::cast).map(row -> row.getString("id")).collect(Collectors.toSet()));
        ok("updateRole", ROOT + "/roles/" + scopeRole,
                object("dataScope", "CUSTOM", "deptIds", new JsonArray().add(dept)));
        var customPage = json(ok("listUsers", ROOT + "/users?" + wideRange, null, deptToken));
        assertEquals(3, customPage.getLong("total"));
        assertEquals(Set.of(inDept, deptPeer, childUser), customPage.getJsonArray("items").stream()
                .map(JsonObject.class::cast).map(row -> row.getString("id")).collect(Collectors.toSet()));

        var auditRange = "&from=2030-06-01T00:00:00.000Z&to=2030-07-01T00:00:00.000Z&pageSize=100";
        String adminId = env.sqlString("SELECT id FROM sys_user WHERE username='admin'");
        insertAudit("CrEaTe_User", "kw_match", null, "req-filter-1", LocalDateTime.of(2030, 6, 1, 0, 0));
        insertAudit("create%User", "no_match", null, "req-filter-2", LocalDateTime.of(2030, 6, 1, 0, 0));
        insertAudit("create!User", "no_match", null, "req-filter-3", LocalDateTime.of(2030, 6, 1, 0, 0));
        insertAudit("deleteUser", "kw_match", null, "req-filter-4", LocalDateTime.of(2030, 6, 1, 0, 0));
        insertAudit("personaloNly", "kw_match", adminId, "req-filter-5", LocalDateTime.of(2030, 6, 1, 0, 0));
        insertAudit("createUser", "no_match", null, "req-filter-6", LocalDateTime.of(2030, 6, 1, 0, 0));

        var byAction = json(ok("listAuditLogs", ROOT + "/audit-logs?action=cReAtE_uSeR" + auditRange));
        assertEquals(1, byAction.getLong("total"));
        assertEquals("CrEaTe_User", byAction.getJsonArray("items").getJsonObject(0).getString("action"));
        var caseInsensitive = json(ok("listAuditLogs", ROOT + "/audit-logs?action=CREATEUSER" + auditRange));
        assertEquals(1, caseInsensitive.getLong("total"));
        assertEquals("createUser", caseInsensitive.getJsonArray("items").getJsonObject(0).getString("action"));
        assertEquals(0, json(ok("listAuditLogs", ROOT + "/audit-logs?action=créate" + auditRange)).getLong("total"));
        assertEquals(1, json(ok("listAuditLogs", ROOT + "/audit-logs?action=%25" + auditRange)).getLong("total"));
        assertEquals(1, json(ok("listAuditLogs", ROOT + "/audit-logs?action=_" + auditRange)).getLong("total"));
        assertEquals(1, json(ok("listAuditLogs", ROOT + "/audit-logs?action=!" + auditRange)).getLong("total"));
        var combined = json(ok("listAuditLogs", ROOT + "/audit-logs?keyword=kw_match&action=create" + auditRange));
        assertEquals(1, combined.getLong("total"));
        assertEquals("CrEaTe_User", combined.getJsonArray("items").getJsonObject(0).getString("action"));
        assertEquals(0, json(ok("listAuditLogs", ROOT + "/audit-logs?action=no-such-action" + auditRange)).getLong("total"));

        var rawIds = new ArrayList<String>();
        for (String request : List.of("req-filter-1", "req-filter-2", "req-filter-3", "req-filter-6"))
            rawIds.add(env.sqlString("SELECT id FROM sys_audit_log WHERE request_id='" + request + "'"));
        List<String> matchingIds = rawIds.stream()
                .sorted((left, right) -> new java.math.BigInteger(left).compareTo(new java.math.BigInteger(right))).toList();
        String auditPages = "&from=2030-06-01T00:00:00.000Z&to=2030-07-01T00:00:00.000Z&action=create&sort=createdAt&pageSize=1";
        var walkedIds = new ArrayList<String>();
        for (int page = 1; page <= matchingIds.size(); page++) {
            var auditPage = json(ok("listAuditLogs", ROOT + "/audit-logs?" + auditPages + "&page=" + page));
            assertEquals(4, auditPage.getLong("total"));
            assertEquals(1, auditPage.getJsonArray("items").size());
            walkedIds.add(auditPage.getJsonArray("items").getJsonObject(0).getString("id"));
        }
        assertEquals(matchingIds, walkedIds);
        var auditBeyond = json(ok("listAuditLogs", ROOT + "/audit-logs?" + auditPages + "&page=9"));
        assertEquals(4, auditBeyond.getLong("total"));
        assertTrue(auditBeyond.getJsonArray("items").isEmpty());

        var personal = json(ok("listMyAuditLogs", ROOT + "/profile/audit-logs?keyword=personaloNly"));
        assertTrue(personal.getLong("total") >= 1);
        var spoofed = json(ok("listMyAuditLogs", ROOT + "/profile/audit-logs?keyword=personaloNly&action=create&actorUserId=" + self, null, access));
        assertEquals(personal.getLong("total"), spoofed.getLong("total"));
        assertEquals(0, json(ok("listMyAuditLogs", ROOT + "/profile/audit-logs?keyword=personaloNly", null, selfToken)).getLong("total"));

        String tieA = createUser("filter_tie_a", null);
        String tieB = createUser("filter_tie_b", null);
        setCreatedAt(tieA, LocalDateTime.of(2030, 8, 1, 0, 0));
        setCreatedAt(tieB, LocalDateTime.of(2030, 8, 1, 0, 0));
        String tieRange = "from=2030-08-01T00:00:00.000Z&to=2030-08-02T00:00:00.000Z&sort=createdAt&pageSize=1";
        var tieFirst = json(ok("listUsers", ROOT + "/users?" + tieRange + "&page=1"));
        var tieSecond = json(ok("listUsers", ROOT + "/users?" + tieRange + "&page=2"));
        assertEquals(2, tieFirst.getLong("total"));
        assertEquals(2, tieSecond.getLong("total"));
        assertEquals(List.of(tieA, tieB).stream().sorted((left, right) ->
                        new java.math.BigInteger(left).compareTo(new java.math.BigInteger(right))).toList(),
                List.of(tieFirst.getJsonArray("items").getJsonObject(0).getString("id"),
                        tieSecond.getJsonArray("items").getJsonObject(0).getString("id")));

        assertStatus(400, call("GET", ROOT + "/users?from=2030-01-01T00:00:00Z", null, access));
        assertStatus(400, call("GET", ROOT + "/audit-logs?action=" + "x".repeat(65), null, access));
    }

    @Test @Order(10) void dashboardActivityAggregatesBucketsAndRespectsPermissionAndTimeZone() throws Exception {
        clearLoginLimits();
        access = login("admin", env.seedPassword).getString("accessToken");
        assertStatus(401, call("GET", ROOT + "/dashboard/activity", null, null));
        assertStatus(400, call("GET", ROOT + "/dashboard/activity?tz=Invalid/Zone", null, access));
        assertStatus(400, call("GET", ROOT + "/dashboard/activity?tz=", null, access));

        String regularId = createUser("dash_regular", null);
        String otherId = createUser("dash_other", null);
        clearLoginLimits();
        String regularToken = login("dash_regular", USER_PASSWORD).getString("accessToken");

        // Verify summary reflects enabledUserCount after disabling dash_other
        var beforeDisable = json(ok("getDashboardSummary", ROOT + "/dashboard/summary"));
        ok("setUserStatus", ROOT + "/users/" + otherId + "/status", object("enabled", false));
        var afterDisable = json(ok("getDashboardSummary", ROOT + "/dashboard/summary"));
        assertEquals(beforeDisable.getLong("userCount"), afterDisable.getLong("userCount"));
        assertEquals(beforeDisable.getLong("enabledUserCount") - 1, afterDisable.getLong("enabledUserCount"));

        LocalDate todayUtc = LocalDate.now(ZoneOffset.UTC);
        LocalDateTime regDay2Evening = todayUtc.minusDays(2).atTime(20, 0);
        LocalDateTime regDay1Morning = todayUtc.minusDays(1).atTime(2, 0);
        LocalDateTime regOld = todayUtc.minusDays(10).atTime(12, 0);
        LocalDateTime regRecent1 = todayUtc.minusDays(1).atTime(10, 0);
        LocalDateTime regRecent2 = todayUtc.minusDays(1).atTime(11, 0);
        LocalDateTime regRecent3 = todayUtc.minusDays(1).atTime(12, 0);
        LocalDateTime otherNewer1 = todayUtc.minusDays(1).atTime(15, 0);
        LocalDateTime otherNewer2 = todayUtc.minusDays(1).atTime(16, 0);

        insertAuditBatch(List.of(
                new AuditSeed(regularId, "dash_regular", "reg-old", regOld),
                new AuditSeed(regularId, "dash_regular", "reg-day2-20z", regDay2Evening),
                new AuditSeed(regularId, "dash_regular", "reg-day1-02z", regDay1Morning),
                new AuditSeed(regularId, "dash_regular", "reg-recent-1", regRecent1),
                new AuditSeed(regularId, "dash_regular", "reg-recent-2", regRecent2),
                new AuditSeed(regularId, "dash_regular", "reg-recent-3", regRecent3),
                new AuditSeed(otherId, "dash_other", "other-newer-1", otherNewer1),
                new AuditSeed(otherId, "dash_other", "other-newer-2", otherNewer2)
        ));

        // Regular user (without sys:audit:read) sees ONLY their own logs in UTC, Asia/Shanghai, and America/New_York
        var regUtc = json(ok("getDashboardActivity", ROOT + "/dashboard/activity?tz=UTC", null, regularToken));
        assertEquals("UTC", regUtc.getString("timeZone"));
        assertEquals(7, regUtc.getJsonArray("buckets").size());
        var regUtcBuckets = bucketMap(regUtc.getJsonArray("buckets"));
        assertEquals(1L, regUtcBuckets.get(todayUtc.minusDays(2).toString()));
        assertEquals(4L, regUtcBuckets.get(todayUtc.minusDays(1).toString()));
        var regRecent = regUtc.getJsonArray("recent");
        assertEquals(5, regRecent.size());
        for (int i = 0; i < regRecent.size(); i++) {
            assertEquals(regularId, regRecent.getJsonObject(i).getString("actorUserId"));
        }
        assertFalse(regRecent.encode().contains("dash_other"));

        var regShanghai = json(ok("getDashboardActivity", ROOT + "/dashboard/activity?tz=Asia/Shanghai", null, regularToken));
        assertEquals("Asia/Shanghai", regShanghai.getString("timeZone"));
        var shanghaiBuckets = bucketMap(regShanghai.getJsonArray("buckets"));
        String shiftedShanghaiDate = regDay2Evening.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
        assertEquals(todayUtc.minusDays(1).toString(), shiftedShanghaiDate);
        assertEquals(5L, shanghaiBuckets.get(shiftedShanghaiDate));

        var regNewYork = json(ok("getDashboardActivity", ROOT + "/dashboard/activity?tz=America/New_York", null, regularToken));
        assertEquals("America/New_York", regNewYork.getString("timeZone"));
        var nyBuckets = bucketMap(regNewYork.getJsonArray("buckets"));
        String shiftedNyDate = regDay1Morning.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(ZoneId.of("America/New_York")).toLocalDate().toString();
        assertEquals(todayUtc.minusDays(2).toString(), shiftedNyDate);
        assertEquals(2L, nyBuckets.get(shiftedNyDate));

        // Admin user (with sys:audit:read) includes both dash_regular and dash_other rows
        var adminUtc = json(ok("getDashboardActivity", ROOT + "/dashboard/activity?tz=UTC"));
        var adminBuckets = bucketMap(adminUtc.getJsonArray("buckets"));
        assertTrue(adminBuckets.get(todayUtc.minusDays(1).toString()) >= 6L);
        assertEquals(5, adminUtc.getJsonArray("recent").size());
    }

    private record AuditSeed(String actorId, String actorUsername, String requestId, LocalDateTime createdAt) {}

    private void insertAuditBatch(List<AuditSeed> rows) throws Exception {
        String placeholders = String.join(",", java.util.Collections.nCopies(rows.size(), "(?,?,?,?,?,?,?,?,?,?,?,?,?)"));
        List<Object> params = new ArrayList<>(rows.size() * 13);
        for (AuditSeed row : rows) {
            params.add(new BigDecimal(row.actorId()));
            params.add(row.actorUsername());
            params.add("dashboard");
            params.add("syntheticActivity");
            params.add(null);
            params.add(null);
            params.add("synthetic " + row.requestId());
            params.add(row.requestId());
            params.add("127.0.0.1");
            params.add("test");
            params.add("SUCCESS");
            params.add(1);
            params.add(row.createdAt());
        }
        await(env.setup.preparedQuery(
                "INSERT INTO sys_audit_log (actor_user_id,actor_username,module,action,target_type,target_id,summary,request_id,ip,user_agent,status,duration_ms,created_at) VALUES "
                        + placeholders)
                .execute(Tuple.wrap(params)));
    }

    private static Map<String, Long> bucketMap(JsonArray buckets) {
        var map = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < buckets.size(); i++) {
            var item = buckets.getJsonObject(i);
            map.put(item.getString("date"), item.getLong("count"));
        }
        return map;
    }

    private void clearLoginLimits() throws Exception {
        var keys = await(env.redis.send(Request.cmd(Command.KEYS).arg(env.prefix + "limit:login-*")));
        for (Object key : keys) await(env.redis.send(Request.cmd(Command.DEL).arg(key.toString())));
    }

    private void setCreatedAt(String id, LocalDateTime createdAt) throws Exception {
        await(env.setup.preparedQuery("UPDATE sys_user SET created_at=? WHERE id=?")
                .execute(Tuple.of(createdAt, new BigDecimal(id))));
    }

    private void insertAudit(String action, String actorUsername, String actorId, String requestId, LocalDateTime createdAt) throws Exception {
        await(env.setup.preparedQuery("""
                INSERT INTO sys_audit_log (actor_user_id,actor_username,module,action,target_type,target_id,summary,request_id,ip,user_agent,status,duration_ms,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """).execute(Tuple.of(actorId == null ? null : new BigDecimal(actorId), actorUsername,
                "filter", action, null, null, "synthetic filter row", requestId, "127.0.0.1", "test",
                "SUCCESS", 1, createdAt)));
    }

    private void avatar() throws Exception {
        var png = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aD2kAAAAASUVORK5CYII=");
        String boundary = "admin-test-" + UUID.randomUUID();
        var bytes = new java.io.ByteArrayOutputStream();
        bytes.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"avatar.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        bytes.write(png);
        bytes.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + ROOT + "/profile/avatar"))
                .header("Authorization", "Bearer " + access).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
        var result = http.send(request, HttpResponse.BodyHandlers.ofString());
        check("uploadAvatar", result);
        String url = json(result).getString("avatarUrl");
        var image = http.send(request(env.port, "GET", url, null, null, null), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, image.statusCode());
        assertEquals("image/png", image.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(png, image.body());
    }

    private Set<String> visibleUsers(String token, int port) throws Exception {
        var response = http.send(request(port, "GET", ROOT + "/users?pageSize=100", null, token, null), HttpResponse.BodyHandlers.ofString());
        assertStatus(200, response);
        return json(response).getJsonArray("items").stream().map(JsonObject.class::cast)
                .map(row -> row.getString("id")).collect(Collectors.toSet());
    }

    private void exactlyOneAudit(String request, String action) throws Exception {
        String where = " FROM sys_audit_log WHERE request_id='" + request + "' AND action='" + action + "'";
        for (int times = 0; times < 30; times++) {
            if (!env.sqlString("SELECT COUNT(*)" + where).equals("0")) break;
            Thread.sleep(25);
        }
        assertEquals("1", env.sqlString("SELECT COUNT(*)" + where));
        assertEquals("SUCCESS", env.sqlString("SELECT status" + where));
    }

    private static String line(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try { return reader.readLine(); }
            catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }).get(6, TimeUnit.SECONDS);
    }

    private String createUser(String username, String dept, String... roles) throws Exception {
        return id(ok("createUser", ROOT + "/users", object("username", username, "password", USER_PASSWORD,
                "nickname", username, "deptId", dept, "roleIds", new JsonArray(List.of(roles)))));
    }

    private JsonObject login(String user, String password) throws Exception {
        return json(ok("login", ROOT + "/auth/login", object("username", user, "password", password), null));
    }

    private HttpResponse<String> ok(String operation, String path) throws Exception { return ok(operation, path, null, access); }
    private HttpResponse<String> ok(String operation, String path, JsonObject body) throws Exception { return ok(operation, path, body, access); }
    private HttpResponse<String> ok(String operation, String path, JsonObject body, String token) throws Exception {
        return ok(operation, path, body, token, env.port);
    }

    private HttpResponse<String> ok(String operation, String path, JsonObject body, String token, int port) throws Exception {
        var response = http.send(request(port, operations.get(operation).method().name(), path, body, token, null),
                HttpResponse.BodyHandlers.ofString());
        check(operation, response);
        return response;
    }

    private void check(String operation, HttpResponse<String> response) {
        var definition = operations.get(operation);
        assertEquals(definition.success(), response.statusCode(), operation + " " + response.body());
        assertTrue(response.headers().firstValue("X-Request-Id").isPresent());
        if (definition.noStore()) assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        if (response.statusCode() == 204) assertTrue(response.body().isEmpty());
        else contract.validateResponse(definition, Json.decodeValue(response.body()));
        covered.add(operation);
        if (definition.audit()) successfulAudit.put(response.headers().firstValue("X-Request-Id").orElseThrow(), operation);
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String token) throws Exception {
        return sendAsync(method, path, body, token).get(6, TimeUnit.SECONDS);
    }

    private CompletableFuture<HttpResponse<String>> sendAsync(String method, String path, JsonObject body, String token) {
        return http.sendAsync(request(env.port, method, path, body, token, null), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest request(int port, String method, String path, JsonObject body, String token, String requestId) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("X-Request-Id", requestId == null ? UUID.randomUUID().toString() : requestId);
        if (body != null) request.header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.encode())).build();
    }

    private static void assertStatus(int status, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        if (status >= 400) {
            var error = json(response);
            assertEquals(status, error.getInteger("status"));
            assertNotNull(error.getString("errorCode"));
            assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(), error.getString("requestId"));
        }
    }

    private static String id(HttpResponse<String> response) { return json(response).getString("id"); }
    private static JsonObject json(HttpResponse<String> response) { return new JsonObject(response.body()); }
    private static JsonObject object(Object... pairs) {
        var json = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
        return json;
    }
}
