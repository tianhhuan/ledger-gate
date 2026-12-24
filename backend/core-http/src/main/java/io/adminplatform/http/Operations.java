package io.adminplatform.http;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands;
import io.adminplatform.api.ModuleRegistry;
import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.adminplatform.persistence.*;
import io.adminplatform.runtime.EventHub;
import io.adminplatform.security.Authentication;
import io.adminplatform.security.CryptoWorkers;
import io.adminplatform.security.Sessions;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Operations {
    private final UserRepository users;
    private final RoleRepository roles;
    private final MenuRepository menus;
    private final DeptRepository departments;
    private final DictRepository dictionaries;
    private final ConfigRepository configs;
    private final AuditLogRepository audit;
    private final DashboardRepository dashboard;
    private final Authentication auth;
    private final Sessions sessions;
    private final CryptoWorkers workers;
    private final EventStreams streams;
    private final Readiness readiness;
    private final ModuleRegistry modules;

    public Operations(UserRepository users, RoleRepository roles, MenuRepository menus, DeptRepository departments,
                      DictRepository dictionaries, ConfigRepository configs, AuditLogRepository audit,
                      DashboardRepository dashboard, Authentication auth, Sessions sessions, CryptoWorkers workers,
                      EventHub hub, Readiness readiness, ModuleRegistry modules) {
        this.users = users;
        this.roles = roles;
        this.menus = menus;
        this.departments = departments;
        this.dictionaries = dictionaries;
        this.configs = configs;
        this.audit = audit;
        this.dashboard = dashboard;
        this.auth = auth;
        this.sessions = sessions;
        this.workers = workers;
        this.streams = new EventStreams(auth, hub);
        this.readiness = readiness;
        this.modules = modules;
    }

    Authentication auth() { return auth; }
    Readiness readiness() { return readiness; }
    UserRepository users() { return users; }
    EventStreams streams() { return streams; }

    Future<?> execute(String operation, RoutingContext ctx, Avatars avatars) {
        Map<String, Object> params = ctx.get("parameters");
        WriteCommand body = ctx.get("command");
        AuthCommands.Identity identity = ctx.get("identity");
        Actor actor = identity == null ? null : identity.actor();
        PageQuery page = Contract.page(params);
        return switch (operation) {
            case "liveness" -> Future.succeededFuture(health());
            case "readiness" -> readiness.verify().map(health()).recover(failure ->
                    Future.failedFuture(new ApiException(503, "SERVICE_UNAVAILABLE", serviceMessage(failure))));
            case "getCaptcha" -> auth.captcha(client(ctx).ip());
            case "login" -> auth.login(new AuthCommands.Login(body.text("username"), body.text("password"),
                    body.text("captchaId"), body.text("captchaCode")), client(ctx)).map(issued -> issuedTokens(ctx, issued));
            case "refreshTokens" -> auth.refresh(new AuthCommands.Refresh(body.text("refreshToken")), client(ctx).ip())
                    .map(issued -> issuedTokens(ctx, issued));
            case "logout" -> sessions.revoke(identity.sessionId()).map(revoked -> {
                ctx.put("auditTargetId", identity.sessionId());
                return new JsonObject().put("revoked", revoked);
            });
            case "getCurrentUser" -> users.profile(actor).compose(profile -> roles.userOptions(actor.id()).map(options ->
                    new JsonObject().put("profile", profile).put("roles", options).put("sessionId", identity.sessionId())
                            .put("permissions", new JsonArray(actor.permissions().stream().sorted().toList()))));
            case "updateProfile" -> users.editProfile(actor, body);
            case "changePassword" -> changePassword(actor, body);
            case "uploadAvatar" -> avatars.upload(ctx, actor);
            case "listMyAuditLogs" -> audit.list(page, actor.id());
            case "getDashboardSummary" -> dashboard.summary(actor).compose(summary -> sessions.list(null)
                    .compose(list -> users.visibleSessionUsers(actor, list.stream().map(Sessions.Session::userId).distinct().toList())
                            .map(visible -> summary.put("onlineSessionCount", list.stream()
                                    .filter(session -> visible.contains(session.userId())).count()))));
            case "getDashboardActivity" -> dashboard.activity(actor, param(params, "tz"));
            case "listUsers" -> users.list(actor, page);
            case "createUser" -> workers.hash(body.text("password"))
                    .compose(hash -> auth.changeRbac(() -> users.save(actor, null, body, hash)));
            case "getUser" -> users.get(actor, param(params, "userId"));
            case "replaceUser", "updateUser" -> auth.changeRbac(() -> users.save(actor, param(params, "userId"), body, null));
            case "deleteUser", "batchDeleteUsers" -> {
                List<String> ids = operation.equals("deleteUser") ? List.of(param(params, "userId")) : body.ids("ids");
                yield auth.changeRbac(() -> users.delete(actor, ids)).compose(deleted ->
                        Future.all(deleted.stream().map(sessions::revokeUser).toList())
                                .map(ignored -> new JsonObject().put("deletedIds", new JsonArray(deleted))));
            }
            case "setUserStatus" -> {
                String id = param(params, "userId");
                boolean enabled = body.flag("enabled");
                yield auth.changeRbac(() -> users.status(actor, id, enabled))
                        .compose(result -> (enabled ? Future.succeededFuture() : sessions.revokeUser(id)).map(result));
            }
            case "resetUserPassword" -> {
                String id = param(params, "userId");
                yield workers.hash(body.text("newPassword")).compose(hash -> users.reset(actor, id, hash))
                        .compose(result -> sessions.revokeUser(id).map(result));
            }
            case "getDeptTree" -> departments.tree(actor);
            case "listDepts" -> departments.list(actor, page);
            case "getDept" -> departments.get(actor, param(params, "deptId"));
            case "createDept" -> auth.changeRbac(() -> departments.save(actor, null, body));
            case "replaceDept", "updateDept" -> auth.changeRbac(() -> departments.save(actor, param(params, "deptId"), body));
            case "deleteDept" -> auth.changeRbac(() -> departments.delete(actor, param(params, "deptId")));
            case "listRoleOptions" -> roles.options(actor);
            case "listRoles" -> roles.list(actor, page);
            case "getRole" -> roles.get(actor, param(params, "roleId"));
            case "createRole" -> auth.changeRbac(() -> roles.save(actor, null, body));
            case "replaceRole", "updateRole" -> auth.changeRbac(() -> roles.save(actor, param(params, "roleId"), body));
            case "deleteRole" -> auth.changeRbac(() -> roles.delete(actor, param(params, "roleId")));
            case "assignRoleMenus" -> auth.changeRbac(() -> roles.assignMenus(actor, param(params, "roleId"), body.ids("menuIds")));
            case "getNavigation" -> menus.navigation(actor, modules.enabledKeys());
            case "getMenuTree" -> menus.tree();
            case "listMenus" -> menus.list(page);
            case "getMenu" -> menus.get(param(params, "menuId"));
            case "createMenu" -> auth.changeRbac(() -> menus.save(actor, null, body));
            case "replaceMenu", "updateMenu" -> auth.changeRbac(() -> menus.save(actor, param(params, "menuId"), body));
            case "deleteMenu" -> auth.changeRbac(() -> menus.delete(actor, param(params, "menuId")));
            case "getDictByCode" -> dictionaries.lookup(param(params, "dictCode"));
            case "listDicts" -> dictionaries.list(page);
            case "getDict" -> dictionaries.get(param(params, "dictId"));
            case "createDict" -> dictionaries.save(actor.id(), null, body);
            case "replaceDict", "updateDict" -> dictionaries.save(actor.id(), param(params, "dictId"), body);
            case "deleteDict" -> dictionaries.delete(param(params, "dictId"));
            case "listDictItems" -> dictionaries.listItems(param(params, "dictId"), page);
            case "getDictItem" -> dictionaries.getItem(param(params, "dictId"), param(params, "itemId"));
            case "createDictItem" -> dictionaries.saveItem(actor.id(), param(params, "dictId"), null, body);
            case "replaceDictItem", "updateDictItem" -> dictionaries.saveItem(actor.id(), param(params, "dictId"), param(params, "itemId"), body);
            case "deleteDictItem" -> dictionaries.deleteItem(param(params, "dictId"), param(params, "itemId"));
            case "listAuditLogs" -> audit.list(page, null);
            case "listOnlineSessions" -> listSessions(identity, page);
            case "revokeOnlineSession" -> {
                String id = param(params, "sessionId");
                yield sessions.revoke(id).map(removed -> {
                    if (!removed) throw ApiException.missing();
                    return null;
                });
            }
            case "listMonitorEvents" -> Future.succeededFuture(streams.list(page));
            case "issueEventTicket" -> auth.ticket(identity);
            case "listSystemModules" -> Future.succeededFuture(new JsonObject().put("items",
                    new JsonArray(modules.modules().stream().map(module -> new JsonObject()
                            .put("key", module.key()).put("name", module.name()).put("version", module.version())
                            .put("description", module.description()).put("enabled", module.enabled())
                            .put("builtin", module.builtin()).put("enableFlag", module.enableFlag())
                            .put("dependencies", new JsonArray(module.dependencies()))).toList())));
            case "listPublicConfigs" -> configs.publicValues();
            case "listAdminConfigs" -> configs.list(page);
            case "updateAdminConfig" -> configs.update(actor.id(), param(params, "configKey"), body.text("configValue"));
            default -> Future.failedFuture(new IllegalStateException("Missing handler for " + operation));
        };
    }

    private Future<JsonObject> changePassword(Actor actor, WriteCommand body) {
        return users.credentials(actor.username()).compose(credentials -> {
            if (credentials == null) throw ApiException.unauthorized();
            return workers.check(body.text("currentPassword"), credentials.hash()).compose(matches -> {
                if (!matches) throw ApiException.forbidden();
                return workers.hash(body.text("newPassword"));
            }).compose(hash -> users.changePassword(actor, credentials.hash(), hash))
                    .compose(profile -> sessions.revokeUser(actor.id()).map(profile));
        });
    }

    private Future<JsonObject> listSessions(AuthCommands.Identity identity, PageQuery page) {
        var sort = Listings.order(page, "-lastSeenAt,sessionId", "createdAt,lastSeenAt,expiresAt,sessionId", "sessionId");
        return sessions.list((String) page.filter("userId")).map(list -> page.slice(list.stream()
                .filter(session -> Listings.matches(page.keyword(), session.username(), session.ip()))
                .map(session -> session.view(identity.sessionId())).sorted(sort).toList()));
    }

    private static String param(Map<String, Object> params, String name) { return (String) params.get(name); }
    private static JsonObject health() { return new JsonObject().put("status", "UP"); }

    private static String serviceMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message != null && (message.startsWith("schema_migrations") || message.startsWith("MySQL schema baseline")
                || message.equals("Redis is unavailable"))) return message;
        return "Application dependencies are not ready";
    }

    static AuthCommands.Client client(RoutingContext ctx) {
        var address = ctx.request().remoteAddress();
        String ip = address == null ? null : address.hostAddress();
        return new AuthCommands.Client(ip == null ? "" : limit(ip, 45), limit(ctx.request().getHeader("User-Agent"), 512));
    }

    static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static JsonObject issuedTokens(RoutingContext ctx, AuthCommands.AuthenticatedTokens issued) {
        AuthCommands.Tokens tokens = issued.tokens();
        ctx.put("auditUserId", issued.userId()).put("auditUsername", issued.username()).put("auditTargetId", tokens.sessionId());
        return new JsonObject().put("tokenType", tokens.tokenType()).put("accessToken", tokens.accessToken())
                .put("accessTokenExpiresIn", tokens.accessTokenExpiresIn()).put("refreshToken", tokens.refreshToken())
                .put("refreshTokenExpiresIn", tokens.refreshTokenExpiresIn()).put("sessionId", tokens.sessionId());
    }
}
