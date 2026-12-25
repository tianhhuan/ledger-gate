package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.function.Supplier;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GwDataPlane {
    private static final String EXCHANGE = GwDataPlane.class.getName();
    private final Supplier<GwConfigSnapshot> configuration;
    private final GwRateLimitAndBudgetService limits;
    private final GwExecutionEngine execution;
    private final GwConcurrencyLimiter concurrency;
    private final GwMetricsRegistry metrics;
    GwTracing tracing;
    private final GwMediaService mediaService;
    private final GwClientIpResolver clientIps;
    private final long maxBodyBytes;
    private final long maxAudioBodyBytes;

    GwDataPlane(Supplier<GwConfigSnapshot> configuration, GwRateLimitAndBudgetService limits,
                GwExecutionEngine execution, GwMediaService mediaService, GwClientIpResolver clientIps,
                GwConcurrencyLimiter concurrency, GwMetricsRegistry metrics,
                long maxBodyBytes, long maxAudioBodyBytes) {
        this.configuration = configuration;
        this.limits = limits;
        this.execution = execution;
        this.concurrency = concurrency;
        this.metrics = metrics;
        this.mediaService = mediaService;
        this.clientIps = clientIps;
        this.maxBodyBytes = maxBodyBytes;
        this.maxAudioBodyBytes = maxAudioBodyBytes;
    }

    void register(Router router) {
        var mediaBodyHandler = BodyHandler.create(false).setBodyLimit(maxBodyBytes).setMergeFormAttributes(false);
        router.get("/v1/models").handler(ctx -> models(ctx, Protocol.OPENAI));
        router.get("/v1beta/models").handler(ctx -> models(ctx, Protocol.GEMINI));
        inference(router.post("/v1/chat/completions"), Protocol.OPENAI, RouteType.CHAT);
        inference(router.post("/v1/responses"), Protocol.OPENAI, RouteType.CHAT, "RESPONSES");
        inference(router.post("/v1/embeddings"), Protocol.OPENAI, RouteType.EMBEDDING);
        inference(router.post("/v1/images/generations"), Protocol.OPENAI, RouteType.IMAGE);
        inference(router.post("/v1/audio/speech"), Protocol.OPENAI, RouteType.AUDIO_TTS, "AUDIO_TTS");
        audioTranscription(router.post("/v1/audio/transcriptions"));
        if (mediaService != null) {
            router.post("/v1/images/edits").handler(ctx -> begin(ctx, Protocol.OPENAI, RouteType.IMAGE))
                    .handler(mediaBodyHandler::handle).handler(ctx -> {
                JsonObject json = null;
                try { json = ctx.body().asJsonObject(); } catch (RuntimeException ignored) {}
                if (json != null && Boolean.TRUE.equals(json.getValue("async"))) {
                    mediaService.submit(ctx, Protocol.OPENAI, RouteType.IMAGE);
                } else {
                    handleSyncImageEdit(ctx);
                }
            });
            router.post("/v1/videos").handler(ctx -> begin(ctx, Protocol.OPENAI, RouteType.VIDEO))
                    .handler(mediaBodyHandler::handle)
                    .handler(ctx -> mediaService.submit(ctx, Protocol.OPENAI, RouteType.VIDEO));
            router.get("/v1/videos/:jobId")
                    .handler(ctx -> begin(ctx, Protocol.OPENAI, RouteType.VIDEO))
                    .handler(ctx -> mediaService.getStatus(ctx, Protocol.OPENAI));
            router.get("/v1/videos/:jobId/content")
                    .handler(ctx -> begin(ctx, Protocol.OPENAI, RouteType.VIDEO))
                    .handler(mediaService::getContent);
            router.postWithRegex("^/v1beta/models/(?<model>[^/:]+):predictLongRunning$")
                    .handler(ctx -> begin(ctx, Protocol.GEMINI, null)).handler(mediaBodyHandler::handle)
                    .handler(ctx -> mediaService.submit(ctx, Protocol.GEMINI, null));
            router.get("/v1beta/operations/:jobId")
                    .handler(ctx -> begin(ctx, Protocol.GEMINI, null))
                    .handler(ctx -> mediaService.getStatus(ctx, Protocol.GEMINI));
            router.get("/v1/media/:jobId/content")
                    .handler(ctx -> begin(ctx, Protocol.OPENAI, null))
                    .handler(mediaService::getContent);
        } else {
            inference(router.post("/v1/images/edits"), Protocol.OPENAI, RouteType.IMAGE);
        }
        inference(router.post("/v1/messages"), Protocol.ANTHROPIC, RouteType.CHAT);
        inference(router.postWithRegex("^/v1beta/models/(?<model>[^/:]+):(?<action>[a-zA-Z]+)$"), Protocol.GEMINI, null);
    }

    private void registerExchange(RoutingContext ctx, GwExchange exchange) {
        ctx.put(EXCHANGE, exchange);
        if (tracing != null) tracing.start(exchange);
    }

    private void begin(RoutingContext ctx, Protocol protocol, RouteType type) {
        metrics.begin(ctx, protocol, type);
        ctx.next();
    }

    private void handleSyncImageEdit(RoutingContext ctx) {
        var exchange = new GwExchange(ctx, Protocol.OPENAI, RouteType.IMAGE, null, null, null, clientIps.resolve(ctx));
        registerExchange(ctx, exchange);
        var snapshot = configuration.get();
        if (snapshot == null) {
            exchange.error(503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable");
            return;
        }
        try {
            if (!authorizeExchange(exchange, snapshot)) return;
        } catch (GwProtocolException failure) {
            exchange.error(failure.status, failure.code, failure.getMessage());
            return;
        } catch (IllegalArgumentException failure) {
            exchange.error(400, "INVALID_REQUEST", "Invalid request parameters");
            return;
        }
        ctx.put(GwConfigSnapshot.class.getName(), snapshot);
        run(ctx);
    }

    private void inference(io.vertx.ext.web.Route endpoint, Protocol protocol, RouteType type) {
        inference(endpoint, protocol, type, null);
    }

    private void inference(io.vertx.ext.web.Route endpoint, Protocol protocol, RouteType type, String apiSurface) {
        var bodyHandler = BodyHandler.create(false).setBodyLimit(maxBodyBytes).setMergeFormAttributes(false);
        endpoint.handler(ctx -> {
            String action = ctx.pathParam("action");
            RouteType routeType = protocol == Protocol.GEMINI ? geminiType(action) : type;
            metrics.begin(ctx, protocol, routeType);
            var exchange = new GwExchange(ctx, protocol, routeType, action, ctx.pathParam("model"), apiSurface, clientIps.resolve(ctx));
            exchange.streaming = "streamGenerateContent".equals(action);
            registerExchange(ctx, exchange);
            if (routeType == null) {
                exchange.error(404, "ACTION_NOT_FOUND", "Model action not found");
                return;
            }
            try {
                var snapshot = configuration.get();
                if (snapshot == null) {
                    exchange.error(503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable");
                    return;
                }
                if (!authorizeExchange(exchange, snapshot)) return;
                ctx.put(GwConfigSnapshot.class.getName(), snapshot);
                ctx.next();
            } catch (GwProtocolException failure) {
                exchange.error(failure.status, failure.code, failure.getMessage());
            } catch (IllegalArgumentException failure) {
                exchange.error(400, "INVALID_REQUEST", "Invalid request parameters");
            }
        });
        endpoint.handler(bodyHandler::handle).handler(this::run).failureHandler(ctx -> {
            GwExchange exchange = ctx.get(EXCHANGE);
            int status = ctx.statusCode();
            if (status == 413) exchange.error(413, "REQUEST_TOO_LARGE", "Request exceeds the maximum size");
            else if (status >= 400 && status < 500) exchange.error(400, "INVALID_REQUEST", "Invalid request");
            else exchange.error(503, "GATEWAY_UNAVAILABLE", "Gateway request failed");
        });
    }

    private void audioTranscription(io.vertx.ext.web.Route endpoint) {
        endpoint.handler(ctx -> {
            metrics.begin(ctx, Protocol.OPENAI, RouteType.AUDIO_STT);
            var exchange = new GwExchange(ctx, Protocol.OPENAI, RouteType.AUDIO_STT, null, null, "AUDIO_STT", clientIps.resolve(ctx));
            registerExchange(ctx, exchange);
            ctx.request().pause();
            GwConfigSnapshot snapshot;
            try {
                snapshot = configuration.get();
                if (snapshot == null) {
                    exchange.error(503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable");
                    return;
                }
                if (!authorizeExchange(exchange, snapshot)) return;
            } catch (GwProtocolException failure) {
                exchange.error(failure.status, failure.code, failure.getMessage());
                return;
            } catch (IllegalArgumentException failure) {
                exchange.error(400, "INVALID_REQUEST", "Invalid request parameters");
                return;
            }
            String contentType = ctx.request().getHeader("Content-Type");
            if (GwMultipartRewriter.extractBoundary(contentType) == null) {
                exchange.error(400, "INVALID_REQUEST", "Expected multipart/form-data with boundary");
                return;
            }
            String contentLengthHeader = ctx.request().getHeader("Content-Length");
            if (contentLengthHeader != null) {
                try {
                    long len = Long.parseLong(contentLengthHeader.strip());
                    if (len > maxAudioBodyBytes) {
                        ctx.response().putHeader("Connection", "close");
                        exchange.error(413, "REQUEST_TOO_LARGE", "Request exceeds the maximum size");
                        return;
                    }
                } catch (NumberFormatException ignored) {}
            }
            var bodyBuffer = io.vertx.core.buffer.Buffer.buffer();
            var exceeded = new boolean[]{false};
            ctx.request().exceptionHandler(failure -> {
                if (!exchange.done()) exchange.error(400, "INVALID_REQUEST", "Failed to read audio request body");
            });
            ctx.request().handler(chunk -> {
                if (exceeded[0] || exchange.done()) return;
                if (bodyBuffer.length() + (long) chunk.length() > maxAudioBodyBytes) {
                    exceeded[0] = true;
                    ctx.request().pause();
                    ctx.response().putHeader("Connection", "close");
                    exchange.error(413, "REQUEST_TOO_LARGE", "Request exceeds the maximum size");
                    return;
                }
                bodyBuffer.appendBuffer(chunk);
            });
            ctx.request().endHandler(ignored -> {
                if (exceeded[0] || exchange.done()) return;
                try {
                    GwMultipartRewriter rewriter = GwMultipartRewriter.parse(contentType, bodyBuffer);
                    exchange.multipartRewriter = rewriter;
                    exchange.model = rewriter.modelCode();
                } catch (GwProtocolException invalid) {
                    exchange.error(invalid.status, invalid.code, invalid.getMessage());
                    return;
                } catch (RuntimeException failure) {
                    exchange.error(400, "INVALID_REQUEST", "Malformed multipart request body");
                    return;
                }
                preflightAndExecute(exchange, snapshot);
            });
            ctx.request().resume();
        });
    }

    private boolean authorizeExchange(GwExchange exchange, GwConfigSnapshot snapshot) {
        RoutingContext ctx = exchange.ctx;
        long authStart = System.nanoTime();
        try {
            exchange.key = authenticate(ctx, snapshot, exchange.clientAddress, Instant.now());
        } finally {
            exchange.diagnostics.timing("authMs", authStart);
        }
        if (exchange.key == null) {
            exchange.error(401, "INVALID_API_KEY", "Invalid or expired API key");
            return false;
        }
        requireRouteType(exchange.key, exchange.type);
        exchange.projectCode = resolveProjectCode(snapshot, exchange.key, ctx);
        return true;
    }

    private void run(RoutingContext ctx) {
        GwExchange exchange = ctx.get(EXCHANGE);
        GwConfigSnapshot snapshot = ctx.get(GwConfigSnapshot.class.getName());
        try {
            exchange.body = ctx.body().asJsonObject();
            if (exchange.body == null) throw new IllegalArgumentException();
            if (exchange.protocol != Protocol.GEMINI) {
                exchange.model = exchange.body.getValue("model") instanceof String model ? model : null;
                exchange.streaming = exchange.type == RouteType.CHAT && Boolean.TRUE.equals(exchange.body.getValue("stream"));
            }
        } catch (RuntimeException failure) {
            exchange.error(400, "INVALID_REQUEST", "Expected a JSON request object");
            return;
        }
        if (exchange.type == RouteType.AUDIO_TTS) {
            Object inputVal = exchange.body.getValue("input");
            if (!(inputVal instanceof String inputText) || inputText.isBlank()) {
                exchange.error(400, "INVALID_REQUEST", "input is required for speech synthesis");
                return;
            }
            exchange.inputCharCount = inputText.codePointCount(0, inputText.length());
        }
        preflightAndExecute(exchange, snapshot);
    }

    private void preflightAndExecute(GwExchange exchange, GwConfigSnapshot snapshot) {
        if (exchange.model == null || exchange.model.isBlank()) {
            exchange.error(400, "MODEL_REQUIRED", "A model is required");
            return;
        }
        var route = snapshot.routes().get(exchange.model);
        if (!exchange.key.allows(exchange.model) || route == null || route.type() != exchange.type) {
            exchange.error(403, "MODEL_NOT_ALLOWED", "Model is not available for this key and endpoint");
            return;
        }
        exchange.route = route;
        Instant now = Instant.now();
        if (!snapshot.month().equals(YearMonth.from(now.atOffset(ZoneOffset.UTC)))) {
            exchange.error(503, "CONFIG_UNAVAILABLE", "Current department budgets are unavailable");
            return;
        }
        String budget = snapshot.budgetLimits().get(exchange.key.deptId());
        if (budget == null) {
            exchange.error(403, "DEPARTMENT_NOT_AVAILABLE", "Department is unavailable");
            return;
        }
        long checkStart = System.nanoTime();
        exchange.diagnostics.preflight();
        limits.check(exchange.key, budget, now).onComplete(result -> {
            exchange.diagnostics.checked(result.failed());
            exchange.diagnostics.timing("preflightMs", checkStart);
            if (result.failed()) exchange.location.failure(result.cause());
            if (exchange.done()) return;
            if (result.failed()) exchange.error(503, "PREFLIGHT_UNAVAILABLE", "Gateway limits are unavailable");
            else if (!"ALLOWED".equals(result.result())) exchange.error(429, result.result(), "Gateway limit exceeded");
            else concurrency.withSlot(exchange.ctx, snapshot, exchange.key, exchange.projectCode,
                    error -> exchange.error(error.status, error.code, error.getMessage()),
                    () -> execution.execute(exchange, snapshot.targets().getOrDefault(route.id(), java.util.List.of())));
        });
    }

    private void models(RoutingContext ctx, Protocol protocol) {
        metrics.begin(ctx, protocol, null);
        var snapshot = configuration.get();
        if (snapshot == null) {
            respond(ctx, 503, GwErrors.body(protocol, 503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable"));
            return;
        }
        Key key;
        try {
            key = authenticate(ctx, snapshot, clientIps.resolve(ctx), Instant.now());
        } catch (GwProtocolException failure) {
            GwMetricsRegistry.rejected(ctx, failure.code);
            respond(ctx, failure.status, GwErrors.body(protocol, failure.status, failure.code, failure.getMessage()));
            return;
        } catch (IllegalArgumentException failure) {
            respond(ctx, 400, GwErrors.body(protocol, 400, "INVALID_REQUEST", "Invalid request parameters"));
            return;
        }
        if (key == null) {
            GwMetricsRegistry.rejected(ctx, "INVALID_API_KEY");
            respond(ctx, 401, GwErrors.body(protocol, 401, "INVALID_API_KEY", "Invalid or expired API key"));
            return;
        }
        var entries = new JsonArray();
        snapshot.routes().values().stream().filter(route -> key.allows(route.model()))
                .sorted(Comparator.comparing(Route::model)).forEach(route -> entries.add(protocol == Protocol.OPENAI
                        ? new JsonObject().put("id", route.model()).put("object", "model").put("created", 0).put("owned_by", "gateway")
                        : new JsonObject().put("name", "models/" + route.model()).put("displayName", route.displayName())
                                .put("supportedGenerationMethods", new JsonArray(switch (route.type()) {
                                    case CHAT -> java.util.List.of("generateContent", "streamGenerateContent");
                                    case EMBEDDING -> java.util.List.of("embedContent");
                                    case IMAGE -> java.util.List.of("generateContent", "predictLongRunning");
                                    case VIDEO -> java.util.List.of("predictLongRunning");
                                    case AUDIO_STT, AUDIO_TTS -> java.util.List.of();
                                }))));
        respond(ctx, 200, protocol == Protocol.OPENAI ? new JsonObject().put("object", "list").put("data", entries)
                : new JsonObject().put("models", entries));
    }

    private static void respond(RoutingContext ctx, int status, JsonObject body) {
        ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(body.toBuffer());
    }

    private static RouteType geminiType(String action) {
        if ("generateContent".equals(action) || "streamGenerateContent".equals(action)) return RouteType.CHAT;
        if ("embedContent".equals(action)) return RouteType.EMBEDDING;
        return null;
    }

    static String resolveProjectCode(GwConfigSnapshot snapshot, Key key, RoutingContext ctx) {
        String raw = ctx.request().getHeader("X-GW-Project");
        if (raw == null || raw.trim().isEmpty()) {
            return key.projectCode();
        }
        String requested = raw.trim();
        if (!key.allowProjectOverride()) {
            throw new GwProtocolException(400, "PROJECT_OVERRIDE_DISABLED",
                    "Virtual key does not allow X-GW-Project override");
        }
        var projects = snapshot == null || snapshot.projects() == null ? java.util.Map.<String, Project>of() : snapshot.projects();
        Project project = projects.get(requested);
        if (project == null || !"ACTIVE".equals(project.status()) || project.deptId() != key.deptId()) {
            throw new GwProtocolException(400, "INVALID_PROJECT",
                    "Project is not found, inactive, or does not belong to key department");
        }
        return project.projectCode();
    }

    static void requireRouteType(Key key, RouteType type) {
        if (!key.allowedRouteTypes().isEmpty() && !key.allowedRouteTypes().contains(type)) {
            throw new GwProtocolException(403, "ROUTE_TYPE_NOT_ALLOWED", "Endpoint route type is not available for this key");
        }
    }

    static Key authenticate(RoutingContext ctx, GwConfigSnapshot snapshot, byte[] clientAddress, Instant now) {
        String plaintext = ctx.request().getHeader("Authorization");
        plaintext = plaintext != null && plaintext.regionMatches(true, 0, "Bearer ", 0, 7)
                ? plaintext.substring(7).strip() : null;
        if (plaintext == null || plaintext.isEmpty()) plaintext = ctx.request().getHeader("x-api-key");
        if (plaintext == null || plaintext.isBlank()) plaintext = ctx.request().getHeader("x-goog-api-key");
        if (plaintext == null || plaintext.isBlank()) plaintext = ctx.queryParams().get("key");
        if (plaintext == null || plaintext.isBlank()) return null;
        String hash = VirtualKeyCodec.sha256(plaintext);
        Key key = snapshot.keysByHash().get(hash);
        boolean secondary = key == null;
        if (secondary) {
            key = snapshot.secondaryKeysByHash().get(hash);
            if (key == null || key.secondaryKeyExpiresAt() == null || !now.isBefore(key.secondaryKeyExpiresAt())) return null;
        }
        if (!"ACTIVE".equals(key.status()) || (key.expiresAt() != null && !now.isBefore(key.expiresAt()))) return null;

        ctx.put("gw.auth.secondary", secondary);
        GwMetricsRegistry.authenticated(ctx);
        if (!key.allowedCidrs().isEmpty() && !GwClientIpResolver.matches(key.allowedCidrs(), clientAddress)) {
            throw new GwProtocolException(403, "IP_NOT_ALLOWED", "Client IP is not allowed for this key");
        }
        return key;
    }
}
