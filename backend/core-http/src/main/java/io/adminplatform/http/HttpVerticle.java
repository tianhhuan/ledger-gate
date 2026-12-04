package io.adminplatform.http;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.AuthPrincipal;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.RealmAuthenticator;
import io.adminplatform.api.WriteCommand;
import io.adminplatform.infra.TraceContext;
import io.adminplatform.runtime.AppConfig;
import io.adminplatform.runtime.Events;
import io.adminplatform.security.AdminRealmAuthenticator;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.CorsHandler;
import io.vertx.mysqlclient.MySQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class HttpVerticle extends VerticleBase {
    private static final Logger LOG = LoggerFactory.getLogger(HttpVerticle.class);
    private final AppConfig.Http config;
    private final Contract contract;
    private final Operations operations;
    private final Events events;
    private final List<AdminExtension.Route> extensions;
    private final Map<String, Function<RoutingContext, Future<?>>> contractHandlers;
    private final List<AdminExtension> plugins;
    private final ExtensionContext extensionContext;
    private HttpServer server;

    public HttpVerticle(AppConfig.Http config, Contract contract, Operations operations, Events events,
                        List<AdminExtension.Route> extensions, Map<String, Function<RoutingContext, Future<?>>> contractHandlers) {
        this(config, contract, operations, events, extensions, contractHandlers, List.of(), defaultExtensionContext(operations));
    }

    private static ExtensionContext defaultExtensionContext(Operations operations) {
        var ctx = new ExtensionContext();
        if (operations != null && operations.auth() != null) {
            ctx.registerAuthenticator(new AdminRealmAuthenticator(operations.auth()));
        }
        return ctx;
    }

    public HttpVerticle(AppConfig.Http config, Contract contract, Operations operations, Events events,
                        List<AdminExtension.Route> extensions, Map<String, Function<RoutingContext, Future<?>>> contractHandlers,
                        List<AdminExtension> plugins, ExtensionContext extensionContext) {
        this.config = config;
        this.contract = contract;
        this.operations = operations;
        this.events = events;
        this.extensions = List.copyOf(extensions);
        this.contractHandlers = Map.copyOf(contractHandlers);
        this.plugins = List.copyOf(plugins);
        this.extensionContext = extensionContext;
    }

    @Override public Future<?> start() {
        var router = Router.router(vertx);
        var avatars = new Avatars(config.avatarDir(), operations == null ? null : operations.users());
        router.route().handler(this::requestId);
        if (!config.corsOrigin().isBlank()) router.route().handler(CorsHandler.create().addOrigin(config.corsOrigin())
                .allowedMethods(Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE, HttpMethod.OPTIONS))
                .allowedHeaders(Set.of("Authorization", "Content-Type", "X-Request-Id", TraceContext.HEADER))
                .exposedHeader("X-Request-Id").exposedHeader(TraceContext.HEADER));
        router.route().handler(this::accessLog);
        plugins.forEach(plugin -> plugin.registerRootRoutes(router, extensionContext));
        router.route().handler(this::timeout);
        contract.operations().stream().filter(op -> !op.extension() || contractHandlers.containsKey(op.id())).sorted(Comparator.comparingInt(op -> op.route().contains(":") ? 1 : 0))
                .forEach(op -> register(router, op, avatars));
        router.get("/avatars/:name").handler(avatars::read);
        extensions.forEach(extension -> router.route(extension.method(), extension.path())
                .handler(ctx -> authenticate(ctx, extension.permission() == null, AdminRealmAuthenticator.SCHEME))
                .handler(ctx -> permission(ctx, extension.permission()))
                .handler(extension.handler()));
        router.route().handler(ctx -> ctx.fail(ApiException.missing()));
        router.route().failureHandler(this::failure);
        return vertx.fileSystem().mkdirs(avatars.uploadDirectory()).compose(ignored -> {
            server = vertx.createHttpServer().requestHandler(router);
            return server.listen(config.port(), config.host()).onSuccess(listening ->
                    LOG.atInfo().addKeyValue("port", listening.actualPort()).log("HTTP server listening"));
        });
    }

    @Override public Future<?> stop() {
        return server == null ? Future.succeededFuture() : server.shutdown(Duration.ofSeconds(5));
    }

    private void register(Router router, Contract.Operation op, Avatars avatars) {
        Route route = router.route(op.method(), op.route()).setName(op.id());
        route.handler(ctx -> {
            ctx.put("operation", op);
            if (op.noTimeout() || op.stream()) {
                Long timerId = ctx.get("timeoutTimerId");
                if (timerId != null) {
                    vertx.cancelTimer(timerId);
                    ctx.remove("timeoutTimerId");
                }
            }
            if (op.audit()) RequestLifecycle.get(ctx).add(() -> audit(ctx, op));
            if (operations != null && operations.readiness() != null && !op.module().equals("health")) {
                operations.readiness().require();
            }
            if (op.mediaType() != null && !ctx.request().isEnded()) ctx.request().pause();
            ctx.next();
        });
        route.handler(ctx -> {
            if (op.stream()) {
                // Tickets have their own authentication path and must never enter bearer authentication.
                var params = contract.parameters(op, ctx);
                String permission = op.permission() == null ? "sys:event:stream" : op.permission();
                if (operations != null && operations.auth() != null) {
                    operations.auth().consumeTicket((String) params.get("ticket"), permission).onComplete(result -> {
                        if (!active(ctx)) return;
                        if (result.failed()) ctx.fail(result.cause());
                        else completeAuthentication(ctx, result.result());
                    });
                } else {
                    authenticateStreamFallback(ctx, op, (String) params.get("ticket"));
                }
            } else authenticate(ctx, op.publicRoute(), op.securityScheme());
        });
        route.handler(ctx -> permission(ctx, op.permission()));
        if (op.mediaType() != null) {
            boolean multipart = "multipart/form-data".equals(op.mediaType());
            if (op.bodyRequired()) route.handler(ctx -> {
                requireContentType(ctx, op.mediaType());
                ctx.next();
            });
            BodyHandler reader = multipart ? BodyHandler.create(avatars.uploadDirectory())
                    .setBodyLimit(Avatars.FILE_LIMIT + 16384).setMergeFormAttributes(false).setDeleteUploadedFilesOnEnd(true)
                    : BodyHandler.create(false).setBodyLimit(256 * 1024);
            // The request was paused before async authentication, so the body can be read after permission checks.
            route.handler(reader::handle);
        }
        route.handler(ctx -> {
            if (!active(ctx)) return;
            ctx.put("parameters", contract.parameters(op, ctx));
            if ("application/json".equals(op.mediaType()) && (op.bodyRequired() || !ctx.body().isEmpty())) {
                if (!op.bodyRequired()) requireContentType(ctx, op.mediaType());
                JsonObject body;
                try { body = ctx.body().asJsonObject(); }
                catch (RuntimeException failure) { throw ApiException.invalid("body", "Malformed JSON object"); }
                contract.validate(op, body);
                if (op.extension()) ctx.put("jsonBody", body);
                else ctx.put("command", WriteCommand.from(body));
            }
            ctx.next();
        });
        route.handler(ctx -> {
            if (op.stream()) {
                var handler = contractHandlers.get(op.id());
                if (handler != null) {
                    handler.apply(ctx).onFailure(failure -> {
                        if (active(ctx) && !ctx.response().headWritten()) ctx.fail(failure);
                    });
                } else {
                    operations.streams().open(ctx, ctx.get("identity"));
                }
                return;
            }
            var handler = contractHandlers.get(op.id());
            Future<?> responseFuture = handler == null ? operations.execute(op.id(), ctx, avatars) : handler.apply(ctx);
            responseFuture.onComplete(result -> {
                if (!active(ctx)) return;
                if (result.failed()) {
                    ctx.fail(result.cause());
                    return;
                }
                if (ctx.response().ended() || ctx.response().headWritten()) return;
                if (op.noStore()) ctx.response().putHeader("Cache-Control", "no-store");
                ctx.response().setStatusCode(op.success());
                if (op.success() == 204) ctx.end();
                else {
                    Object response = result.result();
                    if (response instanceof JsonObject json && json.getValue("id") instanceof String id)
                        ctx.put("auditTargetId", id);
                    ctx.json(response);
                }
            });
        });
    }

    private static void requireContentType(RoutingContext ctx, String mediaType) {
        String header = ctx.request().getHeader("Content-Type");
        if (header != null && header.split(";", 2)[0].strip().equalsIgnoreCase(mediaType)) return;
        if ("multipart/form-data".equals(mediaType))
            throw new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Expected multipart/form-data");
        throw ApiException.invalid("body", "Expected application/json");
    }

    private void authenticate(RoutingContext ctx, boolean publicRoute, String securityScheme) {
        if (publicRoute) { ctx.next(); return; }
        String scheme = securityScheme == null ? AdminRealmAuthenticator.SCHEME : securityScheme;
        RealmAuthenticator authenticator = extensionContext.getAuthenticator(scheme).orElse(null);
        if (authenticator == null) {
            LOG.atError().addKeyValue("requestId", (String) ctx.get("requestId"))
                    .addKeyValue("scheme", scheme)
                    .addKeyValue("path", ctx.normalizedPath())
                    .log("No RealmAuthenticator registered for security scheme");
            ctx.fail(new ApiException(500, "INTERNAL_ERROR", "Authentication scheme is not configured"));
            return;
        }
        List<String> headers = ctx.request().headers().getAll("Authorization");
        if (headers.size() != 1 || !headers.getFirst().matches("(?i:Bearer) [A-Za-z0-9_.-]+"))
            throw ApiException.unauthorized();
        authenticator.authenticate(ctx, headers.getFirst().substring(7)).onComplete(result -> {
            if (!active(ctx)) return;
            if (result.failed()) ctx.fail(result.cause());
            else completeAuthentication(ctx, result.result());
        });
    }

    private void authenticateStreamFallback(RoutingContext ctx, Contract.Operation op, String ticket) {
        RealmAuthenticator authenticator = extensionContext.getAuthenticator(op.securityScheme()).orElse(null);
        if (authenticator == null) {
            LOG.atError().addKeyValue("requestId", (String) ctx.get("requestId"))
                    .addKeyValue("operation", op.id())
                    .addKeyValue("scheme", op.securityScheme())
                    .log("No stream authenticator available for security scheme");
            ctx.fail(new ApiException(500, "INTERNAL_ERROR", "Stream authentication is not configured"));
            return;
        }
        authenticator.authenticate(ctx, ticket).onComplete(result -> {
            if (!active(ctx)) return;
            if (result.failed()) ctx.fail(result.cause());
            else completeAuthentication(ctx, result.result());
        });
    }

    private static void completeAuthentication(RoutingContext ctx, AuthPrincipal principal) {
        if (principal == null) {
            ctx.fail(ApiException.unauthorized());
            return;
        }
        ctx.put("principal", principal);
        if (principal instanceof Identity identity) {
            ctx.put("identity", identity);
        }
        ctx.next();
    }

    private void permission(RoutingContext ctx, String permission) {
        AuthPrincipal principal = principal(ctx);
        if (permission != null && (principal == null || !principal.permits(permission))) throw ApiException.forbidden();
        ctx.next();
    }

    private static AuthPrincipal principal(RoutingContext ctx) {
        Object value = ctx.get("principal");
        if (value instanceof AuthPrincipal principal) return principal;
        Object legacy = ctx.get("identity");
        if (legacy instanceof AuthPrincipal principal) return principal;
        return null;
    }

    private void requestId(RoutingContext ctx) {
        String requestId = ctx.request().getHeader("X-Request-Id");
        if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,128}")) requestId = UUID.randomUUID().toString();
        var incomingTrace = ctx.request().headers().getAll(TraceContext.HEADER);
        var trace = TraceContext.start(incomingTrace.size() == 1 ? incomingTrace.getFirst() : null);
        String traceparent = trace.traceparent();
        ctx.put("requestId", requestId).put("startedAt", System.nanoTime())
                .put("traceId", trace.traceId()).put("traceparent", traceparent);
        ctx.response().putHeader(TraceContext.HEADER, traceparent);
        ctx.response().putHeader("X-Request-Id", requestId);
        RequestLifecycle.install(ctx);
        ctx.next();
    }

    private void accessLog(RoutingContext ctx) {
        RequestLifecycle.get(ctx).add(() -> LOG.atInfo().addKeyValue("requestId", (String) ctx.get("requestId"))
                .addKeyValue("traceId", (String) ctx.get("traceId"))
                .addKeyValue("method", ctx.request().method()).addKeyValue("path", ctx.normalizedPath())
                .addKeyValue("status", status(ctx)).addKeyValue("durationMs", elapsed(ctx)).log("HTTP request"));
        ctx.next();
    }

    private void timeout(RoutingContext ctx) {
        long timer = vertx.setTimer(config.timeoutMs(), ignored -> {
            if (active(ctx) && !ctx.response().headWritten()) {
                if ("/health/ready".equals(ctx.normalizedPath()))
                    ctx.fail(new ApiException(503, "SERVICE_UNAVAILABLE", "Readiness check timed out"));
                else ctx.fail(new ApiException(504, "REQUEST_TIMEOUT", "Request timed out"));
            }
        });
        ctx.put("timeoutTimerId", timer);
        RequestLifecycle.get(ctx).add(() -> vertx.cancelTimer(timer));
        ctx.next();
    }

    private void audit(RoutingContext ctx, Contract.Operation op) {
        if (events == null) return;
        AuthPrincipal principal = principal(ctx);
        String action = op.id();
        String target = ctx.get("auditTargetId");
        if (target == null) target = ctx.pathParams().values().stream().reduce((first, last) -> last).orElse(null);
        var client = Operations.client(ctx);
        String outcome = status(ctx) >= 400 ? "FAILED" : "SUCCESS";
        String actorUserId = principal == null
                ? ctx.get("auditUserId")
                : (principal instanceof Identity identity ? identity.actor().id() : Long.toUnsignedString(principal.id()));
        String actorUsername = principal == null ? ctx.get("auditUsername") : principal.subjectName();
        events.audit(new JsonObject().put("actorUserId", actorUserId)
                .put("actorUsername", actorUsername)
                .put("module", op.module()).put("action", action).put("targetType", op.module()).put("targetId", target)
                .put("summary", action).put("requestId", (String) ctx.get("requestId")).put("ip", client.ip())
                .put("userAgent", client.userAgent()).put("status", outcome).put("durationMs", elapsed(ctx)));
    }

    private void failure(RoutingContext ctx) {
        if (ctx.response().closed() || ctx.response().ended()) return;
        if (ctx.response().headWritten()) { ctx.response().end(); return; }
        if (!ctx.request().isEnded()) ctx.request().resume();
        Throwable cause = ctx.failure();
        ApiException error;
        if (cause instanceof ApiException known) error = known;
        else if (cause instanceof MySQLException mysql && Set.of(1062, 1205, 1213, 1451, 1452).contains(mysql.getErrorCode()))
            error = ApiException.conflict("Resource conflicts with existing data or a concurrent change");
        else if (ctx.statusCode() >= 400 && ctx.statusCode() < 500) {
            error = switch (ctx.statusCode()) {
                case 400 -> ApiException.invalid("body", "Invalid request");
                case 404 -> ApiException.missing();
                case 413 -> new ApiException(413, "PAYLOAD_TOO_LARGE", "Request body is too large");
                case 415 -> new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Unsupported request media type");
                default -> new ApiException(ctx.statusCode(), "HTTP_ERROR", "Request rejected");
            };
        } else {
            LOG.atError().addKeyValue("requestId", (String) ctx.get("requestId"))
                    .addKeyValue("traceId", (String) ctx.get("traceId")).setCause(cause).log("Request failed");
            error = new ApiException(500, "INTERNAL_ERROR", "Unexpected server error");
        }
        String requestId = ctx.get("requestId", UUID.randomUUID().toString());
        var body = new JsonObject().put("status", error.status()).put("errorCode", error.code())
                .put("message", error.getMessage()).put("requestId", requestId);
        if (error.field() != null) body.put("fieldErrors", new JsonArray().add(new JsonObject()
                .put("field", Operations.limit(error.field(), 128)).put("message", error.getMessage())));
        if (error.status() == 401) ctx.response().putHeader("WWW-Authenticate", "Bearer");
        ctx.response().setStatusCode(error.status()).putHeader("Cache-Control", "no-store");
        ctx.json(body);
    }

    private static boolean active(RoutingContext ctx) {
        return !ctx.failed() && !ctx.response().ended() && !ctx.response().closed();
    }

    private static int status(RoutingContext ctx) {
        return ctx.response().headWritten() ? ctx.response().getStatusCode() : 499;
    }

    private static long elapsed(RoutingContext ctx) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - (long) ctx.get("startedAt"));
    }
}
