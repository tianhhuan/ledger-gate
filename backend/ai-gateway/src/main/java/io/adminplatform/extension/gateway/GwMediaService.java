package io.adminplatform.extension.gateway;

import io.adminplatform.api.TokenAuthenticator;
import io.adminplatform.infra.TraceContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalMediaJobRequest;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

/**
 * Async media job submission, cross-protocol failover, background poller, and content delivery.
 */
final class GwMediaService {
    private static final Logger LOG = LoggerFactory.getLogger(GwMediaService.class);
    private static final int MAX_CONCURRENT_POLLS = 8;

    private final Vertx vertx;
    private final Pool pool;
    private final HttpClient client;
    private final Supplier<GwConfigSnapshot> configuration;
    private final GwRateLimitAndBudgetService limits;
    private final GwConcurrencyLimiter concurrency;
    private final GwLedgerBridge bridge;
    private final GwCircuitBreaker breaker;
    private final GwRouteSelector selector;
    private final GwMediaStorage storage;
    private final TokenAuthenticator authCommands;
    private final GwClientIpResolver clientIps;
    private final int maxAttempts;
    private final long pollIntervalMs;
    private final long holdTtlSeconds;

    private final AtomicBoolean polling = new AtomicBoolean(false);
    private final Set<String> inFlightJobs = ConcurrentHashMap.newKeySet();
    private long pollTimer = -1;
    private volatile boolean stopped;

    GwMediaService(Vertx vertx, Pool pool, HttpClient client, Supplier<GwConfigSnapshot> configuration,
                   GwRateLimitAndBudgetService limits, GwConcurrencyLimiter concurrency, GwLedgerBridge bridge, GwCircuitBreaker breaker,
                   GwMediaStorage storage, TokenAuthenticator authCommands, GwClientIpResolver clientIps,
                   int maxAttempts, long pollIntervalMs, long holdTtlSeconds) {
        this.vertx = vertx;
        this.pool = pool;
        this.client = client;
        this.configuration = configuration;
        this.limits = limits;
        this.concurrency = concurrency;
        this.bridge = bridge;
        this.breaker = breaker;
        this.selector = new GwRouteSelector(breaker);
        this.storage = storage;
        this.authCommands = authCommands;
        this.clientIps = clientIps;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.pollIntervalMs = Math.max(200L, pollIntervalMs);
        this.holdTtlSeconds = Math.max(60L, holdTtlSeconds);
    }

    void start() {
        stopped = false;
        if (pollTimer == -1) {
            pollTimer = vertx.setPeriodic(pollIntervalMs, ignored -> pollTick());
        }
    }

    void stop() {
        stopped = true;
        if (pollTimer != -1) {
            vertx.cancelTimer(pollTimer);
            pollTimer = -1;
        }
    }

    void pollOnceNow() {
        pollTick();
    }

    void submit(RoutingContext ctx, Protocol protocol, RouteType fixedType) {
        GwConfigSnapshot snapshot = configuration.get();
        if (snapshot == null) {
            respondError(ctx, protocol, 503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable");
            return;
        }
        Key key;
        try {
            key = GwDataPlane.authenticate(ctx, snapshot, clientIps.resolve(ctx), Instant.now());
        } catch (GwProtocolException bad) {
            respondError(ctx, protocol, bad.status, bad.code, bad.getMessage());
            return;
        } catch (IllegalArgumentException bad) {
            respondError(ctx, protocol, 400, "INVALID_REQUEST", "Invalid request parameters");
            return;
        }
        if (key == null) {
            respondError(ctx, protocol, 401, "INVALID_API_KEY", "Invalid or expired API key");
            return;
        }
        String projectCode;
        try {
            if (fixedType != null) GwDataPlane.requireRouteType(key, fixedType);
            projectCode = GwDataPlane.resolveProjectCode(snapshot, key, ctx);
        } catch (GwProtocolException badProject) {
            respondError(ctx, protocol, badProject.status, badProject.code, badProject.getMessage());
            return;
        }
        JsonObject body;
        try {
            body = ctx.body().asJsonObject();
            if (body == null) throw new IllegalArgumentException();
        } catch (RuntimeException bad) {
            respondError(ctx, protocol, 400, "INVALID_REQUEST", "Expected a JSON request object");
            return;
        }
        String modelCode = protocol == Protocol.GEMINI
                ? ctx.pathParam("model")
                : (body.getValue("model") instanceof String m ? m : null);
        if (modelCode == null || modelCode.isBlank()) {
            respondError(ctx, protocol, 400, "MODEL_REQUIRED", "A model is required");
            return;
        }
        Route route = snapshot.routes().get(modelCode);
        if (!key.allows(modelCode) || route == null
                || (fixedType != null && route.type() != fixedType)
                || (route.type() != RouteType.IMAGE && route.type() != RouteType.VIDEO)) {
            respondError(ctx, protocol, 403, "MODEL_NOT_ALLOWED", "Model is not available for this key and endpoint");
            return;
        }
        GwMetricsRegistry.route(ctx, route.type());
        if (fixedType == null) {
            try {
                GwDataPlane.requireRouteType(key, route.type());
            } catch (GwProtocolException bad) {
                respondError(ctx, protocol, bad.status, bad.code, bad.getMessage());
                return;
            }
        }
        Instant now = Instant.now();
        YearMonth month = YearMonth.from(now.atOffset(ZoneOffset.UTC));
        if (!snapshot.month().equals(month)) {
            respondError(ctx, protocol, 503, "CONFIG_UNAVAILABLE", "Current department budgets are unavailable");
            return;
        }
        String deptBudget = snapshot.budgetLimits().get(key.deptId());
        if (deptBudget == null) {
            respondError(ctx, protocol, 403, "DEPARTMENT_NOT_AVAILABLE", "Department is unavailable");
            return;
        }

        CanonicalMediaJobRequest req;
        try {
            req = GwMediaCodec.decodeInbound(protocol, route.type(), modelCode, body);
        } catch (GwProtocolException bad) {
            respondError(ctx, protocol, bad.status, bad.code, bad.getMessage());
            return;
        }

        List<Target> allTargets = snapshot.targets().getOrDefault(route.id(), List.of());
        List<Target> compatible = allTargets.stream()
                .filter(t -> GwUpstreamAdapter.forProtocol(t.provider().protocol()).supports(route.type()))
                .toList();
        if (compatible.isEmpty()) {
            respondError(ctx, protocol, 503, "NO_UPSTREAM", "No compatible upstream target is available");
            return;
        }

        long estimatedNanoUsd;
        try {
            estimatedNanoUsd = GwLedgerBridge.exactAmount(
                    GwPricingCalculator.estimateMediaJobCost(route, compatible.getFirst(), req.toPricingSpec()));
        } catch (ArithmeticException overflow) {
            respondError(ctx, protocol, 400, "COST_OVERFLOW", "Estimated job cost exceeds maximum supported amount");
            return;
        }

        concurrency.withSlot(ctx, snapshot, key, projectCode,
                error -> respondError(ctx, protocol, error.status, error.code, error.getMessage()),
                () -> submitWithSlot(ctx, protocol, key, projectCode, route, req, compatible, now, month,
                        deptBudget, estimatedNanoUsd));
    }

    private void submitWithSlot(RoutingContext ctx, Protocol protocol, Key key, String projectCode, Route route,
                                CanonicalMediaJobRequest req, List<Target> compatible, Instant now, YearMonth month,
                                String deptBudget, long estimatedNanoUsd) {
        limits.checkMedia(key, deptBudget, now).onComplete(preflight -> {
            if (preflight.failed()) {
                respondError(ctx, protocol, 503, "PREFLIGHT_UNAVAILABLE", "Gateway limits are unavailable");
                return;
            }
            if (!"ALLOWED".equals(preflight.result())) {
                respondError(ctx, protocol, 429, preflight.result(), "Gateway limit exceeded");
                return;
            }
            if (ctx.response().closed() || ctx.response().ended()) {
                limits.settleOrReleaseMedia(key.id(), key.deptId(), month, 0L, 0L);
                return;
            }
            String jobId = "mj_" + UUID.randomUUID().toString().replace("-", "");
            Instant holdExpiresAt = now.plusSeconds(holdTtlSeconds);
            bridge.createMediaHold(key.deptId(), month, jobId, estimatedNanoUsd, holdExpiresAt)
                    .onFailure(holdErr -> {
                        limits.settleOrReleaseMedia(key.id(), key.deptId(), month, 0L, 0L);
                        respondError(ctx, protocol, 429, "INSUFFICIENT_BUDGET",
                                holdErr.getMessage() == null ? "Insufficient department budget" : holdErr.getMessage());
                    })
                    .onSuccess(holdId -> limits.reserveMediaFrozen(key.deptId(), month, estimatedNanoUsd)
                            .onComplete(ignored -> attemptSubmit(
                                    ctx, protocol, key, projectCode, route, req, month, jobId, holdId, estimatedNanoUsd,
                                    compatible, new HashSet<>(), true, 0, null)));
        });
    }

    private void attemptSubmit(RoutingContext ctx, Protocol inboundProtocol, Key key, String projectCode, Route route,
                               CanonicalMediaJobRequest req, YearMonth month, String jobId, Long holdId,
                               long estimatedNanoUsd, List<Target> targets, Set<Long> attempted,
                               boolean allowProbe, int lastFailure, String lastErrorMsg) {
        var selected = attempted.size() < maxAttempts ? selector.select(targets, attempted, allowProbe) : null;
        if (selected == null) {
            // All targets failed: void hold, release Redis slot & frozen, persist FAILED record
            String category = lastFailure == 408 || lastFailure == 504 ? "UPSTREAM_TIMEOUT"
                    : (lastFailure == 400 || lastFailure == 422 ? "VALIDATION" : "UPSTREAM_ERROR");
            String msg = lastErrorMsg != null ? lastErrorMsg : "All upstream targets failed";
            bridge.voidMediaHold(jobId, holdId, msg)
                    .compose(ignored -> limits.settleOrReleaseMedia(key.id(), key.deptId(), month, estimatedNanoUsd, 0L))
                    .compose(ignored -> insertFailedJob(ctx, jobId, key, projectCode, route, inboundProtocol, req, estimatedNanoUsd, holdId, category, msg))
                    .onComplete(ignored -> {
                        int status = lastFailure == 429 ? 429 : (lastFailure == 503 ? 503 : 502);
                        String code = lastFailure == 429 ? "UPSTREAM_RATE_LIMITED" : "UPSTREAM_UNAVAILABLE";
                        respondError(ctx, inboundProtocol, status, code, msg);
                    });
            return;
        }

        Target target = selected.target();
        attempted.add(target.id());
        Provider provider = target.provider();
        JsonObject upstreamBody;
        String path;
        try {
            upstreamBody = GwMediaCodec.encodeUpstreamSubmit(provider.protocol(), target.model(), req);
            path = GwMediaCodec.upstreamSubmitPath(provider.protocol(), route.type(), target.model());
        } catch (GwProtocolException bad) {
            breaker.abandonProbe(target.id(), selected.selectedAt());
            attemptSubmit(ctx, inboundProtocol, key, projectCode, route, req, month, jobId, holdId, estimatedNanoUsd,
                    targets, attempted, allowProbe && !selected.probe(), bad.status, bad.getMessage());
            return;
        }

        RequestOptions opts = new RequestOptions()
                .setMethod(HttpMethod.POST)
                .setFollowRedirects(false)
                .setAbsoluteURI(provider.baseUrl() + path)
                .setConnectTimeout(provider.timeoutMs())
                .setIdleTimeout(provider.timeoutMs())
                .setHeaders(GwHttpSupport.forwardRequestContext(ctx, GwMediaJobSupport.upstreamAuthHeaders(provider)))
                .addHeader("Content-Type", "application/json");

        client.request(opts).compose(request -> request.send(upstreamBody.toBuffer()))
                .compose(resp -> resp.body().map(buf -> new UpstreamHttp(resp.statusCode(), buf)))
                .onComplete(ar -> {
                    if (ar.failed()) {
                        breaker.failure(target.id());
                        attemptSubmit(ctx, inboundProtocol, key, projectCode, route, req, month, jobId, holdId, estimatedNanoUsd,
                                targets, attempted, allowProbe && !selected.probe(), 502, ar.cause().getMessage());
                        return;
                    }
                    UpstreamHttp http = ar.result();
                    JsonObject respJson = tryParseJson(http.body);
                    if (http.status == 429 || http.status >= 500) {
                        breaker.failure(target.id());
                        attemptSubmit(ctx, inboundProtocol, key, projectCode, route, req, month, jobId, holdId, estimatedNanoUsd,
                                targets, attempted, allowProbe && !selected.probe(), http.status,
                                respJson != null ? respJson.encode() : "HTTP " + http.status);
                        return;
                    }
                    if (http.status >= 400) {
                        if (selected.probe()) breaker.abandonProbe(target.id(), selected.selectedAt());
                        String msg = respJson != null ? respJson.encode() : "Upstream HTTP " + http.status;
                        String cat = GwMediaCodec.classifyUpstreamError(http.status, null, msg);
                        bridge.voidMediaHold(jobId, holdId, msg)
                                .compose(ignored -> limits.settleOrReleaseMedia(key.id(), key.deptId(), month, estimatedNanoUsd, 0L))
                                .compose(ignored -> insertFailedJob(ctx, jobId, key, projectCode, route, inboundProtocol, req, estimatedNanoUsd, holdId, cat, msg))
                                .onComplete(ignored -> respondError(ctx, inboundProtocol, http.status, cat, msg));
                        return;
                    }

                    String upstreamTaskId = GwMediaCodec.extractUpstreamTaskId(provider.protocol(), respJson);
                    if (upstreamTaskId == null || upstreamTaskId.isBlank()) {
                        breaker.failure(target.id());
                        attemptSubmit(ctx, inboundProtocol, key, projectCode, route, req, month, jobId, holdId, estimatedNanoUsd,
                                targets, attempted, allowProbe && !selected.probe(), 502, "Upstream returned no task id");
                        return;
                    }
                    breaker.success(target.id());
                    Instant now = Instant.now();
                    insertActiveJob(ctx, jobId, key, projectCode, route, target, inboundProtocol, req, upstreamTaskId, estimatedNanoUsd, holdId)
                            .onFailure(dbErr -> {
                                LOG.error("Failed to persist gw_media_job {}", jobId, dbErr);
                                bridge.voidMediaHold(jobId, holdId, "DB persistence failure")
                                        .compose(ignored -> limits.settleOrReleaseMedia(key.id(), key.deptId(), month, estimatedNanoUsd, 0L));
                                respondError(ctx, inboundProtocol, 500, "INTERNAL_ERROR", "Failed to persist media job");
                            })
                            .onSuccess(row -> {
                                GwMediaJobSupport.publishEvent(vertx, row);
                                JsonObject out = GwMediaCodec.encodeInboundStatus(
                                        inboundProtocol, jobId, route.model(), "QUEUED", 0, now, null, null);
                                respondJson(ctx, 200, out);
                            });
                });
    }

    void getStatus(RoutingContext ctx, Protocol protocol) {
        GwConfigSnapshot snapshot = configuration.get();
        if (snapshot == null) {
            respondError(ctx, protocol, 503, "CONFIG_UNAVAILABLE", "Gateway configuration is unavailable");
            return;
        }
        Key key;
        try {
            key = GwDataPlane.authenticate(ctx, snapshot, clientIps.resolve(ctx), Instant.now());
        } catch (GwProtocolException bad) {
            respondError(ctx, protocol, bad.status, bad.code, bad.getMessage());
            return;
        } catch (IllegalArgumentException bad) {
            respondError(ctx, protocol, 400, "INVALID_REQUEST", "Invalid request parameters");
            return;
        }
        if (key == null) {
            respondError(ctx, protocol, 401, "INVALID_API_KEY", "Invalid or expired API key");
            return;
        }
        String jobId = ctx.pathParam("jobId");
        pool.preparedQuery("SELECT * FROM gw_media_job WHERE job_id = ?").execute(Tuple.of(jobId))
                .onFailure(err -> respondError(ctx, protocol, 500, "INTERNAL_ERROR", "Failed to query media job"))
                .onSuccess(rows -> {
                    if (!rows.iterator().hasNext()) {
                        respondError(ctx, protocol, 404, "JOB_NOT_FOUND", "Media job not found");
                        return;
                    }
                    Row row = rows.iterator().next();
                    if (!keyBelongsToJob(key, row)) {
                        respondError(ctx, protocol, 403, "FORBIDDEN", "Virtual key cannot access this media job");
                        return;
                    }
                    Instant createdAt = row.getLocalDateTime("created_at").toInstant(ZoneOffset.UTC);
                    JsonObject out = GwMediaCodec.encodeInboundStatus(
                            protocol,
                            row.getString("job_id"),
                            row.getString("model_code"),
                            row.getString("status"),
                            row.getInteger("progress_pct"),
                            createdAt,
                            row.getString("error_message"),
                            row.getString("failure_category"));
                    respondJson(ctx, 200, out);
                });
    }

    void getContent(RoutingContext ctx) {
        String jobId = ctx.pathParam("jobId");
        authenticateContentCaller(ctx).onFailure(err -> {
            if (err instanceof GwProtocolException gpe) {
                if ("IP_NOT_ALLOWED".equals(gpe.code)) respondError(ctx, Protocol.OPENAI, gpe.status, gpe.code, gpe.getMessage());
                else respondJson(ctx, gpe.status, new JsonObject().put("code", gpe.code).put("message", gpe.getMessage()));
            } else {
                respondJson(ctx, 401, new JsonObject().put("code", "UNAUTHORIZED").put("message", "Unauthorized"));
            }
        }).onSuccess(caller -> pool.preparedQuery("SELECT * FROM gw_media_job WHERE job_id = ?").execute(Tuple.of(jobId))
                .onFailure(err -> respondJson(ctx, 500, new JsonObject().put("code", "INTERNAL_ERROR").put("message", "Database error")))
                .onSuccess(rows -> {
                    if (!rows.iterator().hasNext()) {
                        respondJson(ctx, 404, new JsonObject().put("code", "NOT_FOUND").put("message", "Media job not found"));
                        return;
                    }
                    Row row = rows.iterator().next();
                    long ownerUserId = row.getLong("owner_user_id");
                    long deptId = row.getLong("dept_id");
                    boolean allowed = caller.key() != null
                            ? keyBelongsToJob(caller.key(), row)
                            : caller.scope().seesUsage(ownerUserId, deptId);
                    if (!allowed) {
                        respondJson(ctx, 403, new JsonObject().put("code", "FORBIDDEN").put("message", "Access denied"));
                        return;
                    }
                    String status = row.getString("status");
                    if (!"SUCCEEDED".equals(status)) {
                        respondJson(ctx, 409, new JsonObject().put("code", "JOB_NOT_COMPLETED")
                                .put("message", "Media job is in state " + status));
                        return;
                    }
                    LocalDateTime expires = row.getLocalDateTime("content_expires_at");
                    if (expires != null && expires.toInstant(ZoneOffset.UTC).isBefore(Instant.now())) {
                        respondJson(ctx, 404, new JsonObject().put("code", "CONTENT_EXPIRED").put("message", "Media content has expired"));
                        return;
                    }
                    String mode = row.getString("content_storage_mode");
                    if ("LOCAL_CACHE".equals(mode)) {
                        String path = row.getString("content_path");
                        if (path == null || path.isBlank()) {
                            respondJson(ctx, 404, new JsonObject().put("code", "CONTENT_UNAVAILABLE").put("message", "Cached media content is unavailable"));
                            return;
                        }
                        storage.serveLocalFile(ctx, path, row.getString("content_mime"))
                                .onFailure(err -> {
                                    if (!ctx.response().ended()) {
                                        respondJson(ctx, 404, new JsonObject().put("code", "CONTENT_UNAVAILABLE").put("message", "File unavailable"));
                                    }
                                });
                        return;
                    }
                    // PROXY mode
                    long providerId = row.getLong("provider_id");
                    GwConfigSnapshot snap = configuration.get();
                    Provider provider = findProvider(snap, providerId);
                    if (provider == null) {
                        respondJson(ctx, 404, new JsonObject().put("code", "CONTENT_UNAVAILABLE").put("message", "Upstream provider unavailable"));
                        return;
                    }
                    Protocol upProto = Protocol.valueOf(row.getString("upstream_protocol"));
                    storage.proxyToClient(ctx, upProto, provider, row.getString("upstream_task_id"),
                            row.getString("upstream_content_url")).onFailure(err -> {
                        if (!ctx.response().ended()) {
                            respondJson(ctx, 502, new JsonObject().put("code", "CONTENT_UNAVAILABLE").put("message", "Failed to proxy media content"));
                        }
                    });
                }));
    }

    Future<Void> notifyUpstreamCancel(RoutingContext ctx, long providerId, String upstreamProtocol, String upstreamTaskId) {
        if (upstreamTaskId == null || upstreamTaskId.isBlank()) return Future.succeededFuture();
        Provider provider = findProvider(configuration.get(), providerId);
        if (provider == null) return Future.succeededFuture();
        Protocol proto = Protocol.valueOf(upstreamProtocol);
        String path = proto == Protocol.GEMINI
                ? GwMediaCodec.upstreamPollPath(proto, upstreamTaskId) + ":cancel"
                : GwMediaCodec.upstreamPollPath(proto, upstreamTaskId) + "/cancel";
        RequestOptions opts = new RequestOptions()
                .setMethod(HttpMethod.POST)
                .setFollowRedirects(false)
                .setAbsoluteURI(provider.baseUrl() + path)
                .setConnectTimeout(Math.min(provider.timeoutMs(), 3000))
                .setIdleTimeout(Math.min(provider.timeoutMs(), 3000))
                .setHeaders(GwHttpSupport.forwardRequestContext(ctx, GwMediaJobSupport.upstreamAuthHeaders(provider)));
        return client.request(opts).compose(req -> req.send())
                .<Void>mapEmpty()
                .recover(err -> {
                    LOG.debug("Best-effort upstream cancel ignored for {}: {}", upstreamTaskId, err.getMessage());
                    return Future.succeededFuture();
                });
    }

    private void pollTick() {
        if (stopped || !polling.compareAndSet(false, true)) return;
        pool.preparedQuery("SELECT * FROM gw_media_job WHERE status IN ('QUEUED', 'RUNNING') ORDER BY updated_at ASC LIMIT 50")
                .execute()
                .compose(rows -> {
                    List<Row> jobs = new ArrayList<>();
                    for (Row row : rows) jobs.add(row);
                    return processPollBatch(jobs, 0);
                })
                .compose(ignored -> storage.cleanupExpired(pool).mapEmpty())
                .onFailure(err -> LOG.warn("Media job poller tick failed", err))
                .onComplete(ignored -> polling.set(false));
    }

    private Future<Void> processPollBatch(List<Row> jobs, int offset) {
        if (stopped || offset >= jobs.size()) return Future.succeededFuture();
        int end = Math.min(jobs.size(), offset + MAX_CONCURRENT_POLLS);
        List<Future<?>> futures = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
            Row row = jobs.get(i);
            String jobId = row.getString("job_id");
            if (inFlightJobs.add(jobId)) {
                futures.add(pollSingleJob(row).onComplete(v -> inFlightJobs.remove(jobId)));
            }
        }
        Future<Void> batch = futures.isEmpty() ? Future.succeededFuture() : Future.join(futures).mapEmpty();
        return batch.compose(ignored -> processPollBatch(jobs, end));
    }

    private Future<Void> pollSingleJob(Row row) {
        String jobId = row.getString("job_id");
        String currentStatus = row.getString("status");
        int currentPct = row.getInteger("progress_pct");
        long keyId = row.getLong("virtual_key_id");
        long deptId = row.getLong("dept_id");
        long routeId = row.getLong("route_id");
        long providerId = row.getLong("provider_id");
        long estimatedCost = row.getLong("estimated_cost_nano_usd");
        Long holdId = row.getLong("ledger_hold_id");
        Instant createdAt = row.getLocalDateTime("created_at").toInstant(ZoneOffset.UTC);
        YearMonth cycle = YearMonth.from(createdAt.atOffset(ZoneOffset.UTC));
        Protocol upProto = Protocol.valueOf(row.getString("upstream_protocol"));
        String upstreamTaskId = row.getString("upstream_task_id");

        if (Instant.now().isAfter(createdAt.plusSeconds(holdTtlSeconds))) {
            return failAndReleaseJob(jobId, keyId, deptId, cycle, holdId, estimatedCost, providerId,
                    false, "UPSTREAM_TIMEOUT", "Media job polling exceeded maximum lifetime");
        }

        GwConfigSnapshot snap = configuration.get();
        Provider provider = findProvider(snap, providerId);
        if (provider == null) return Future.succeededFuture();

        JsonObject specJson = row.getJsonObject("spec_json");
        if (specJson == null) specJson = new JsonObject();
        int defaultCount = specJson.getInteger("count", 1);
        int defaultDur = specJson.getInteger("durationSec", 5);
        GwPricingCalculator.MediaSpec pricingSpec = new GwPricingCalculator.MediaSpec(
                defaultCount, defaultDur,
                specJson.getString("resolution"), specJson.getString("resolution"),
                specJson.getString("quality"), specJson.getBoolean("audio"));

        String path = GwMediaCodec.upstreamPollPath(upProto, upstreamTaskId);
        RequestOptions opts = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setFollowRedirects(false)
                .setAbsoluteURI(provider.baseUrl() + path)
                .setConnectTimeout(provider.timeoutMs())
                .setIdleTimeout(provider.timeoutMs())
                .setHeaders(GwMediaJobSupport.upstreamAuthHeaders(provider));

        return client.request(opts)
                .compose(req -> req.send())
                .compose(resp -> resp.body().map(buf -> new UpstreamHttp(resp.statusCode(), buf)))
                .compose(http -> {
                    if (http.status == 429 || http.status >= 500) {
                        // Transient upstream error during poll: retry on next tick
                        return Future.succeededFuture();
                    }
                    JsonObject body = tryParseJson(http.body);
                    GwMediaCodec.UpstreamPollResult poll = GwMediaCodec.decodeUpstreamPoll(
                            upProto, http.status, body, defaultCount, defaultDur);
                    if ("QUEUED".equals(poll.status()) || "RUNNING".equals(poll.status())) {
                        if (!poll.status().equals(currentStatus) || poll.progressPct() != currentPct) {
                            return pool.preparedQuery(
                                    "UPDATE gw_media_job SET status=?, progress_pct=?, updated_at=UTC_TIMESTAMP(3) " +
                                            "WHERE job_id=? AND status IN ('QUEUED','RUNNING')")
                                    .execute(Tuple.of(poll.status(), poll.progressPct(), jobId))
                                    .compose(res -> res.rowCount() > 0 ? publishByJobId(jobId) : Future.succeededFuture());
                        }
                        return Future.succeededFuture();
                    }
                    if ("CANCELED".equals(poll.status())) {
                        return cancelAndReleaseJob(jobId, keyId, deptId, cycle, holdId, estimatedCost);
                    }
                    if ("FAILED".equals(poll.status())) {
                        boolean chargeSafety = "SAFETY_BLOCK".equals(poll.failureCategory()) && provider.chargeOnSafetyBlock();
                        return failAndReleaseJob(jobId, keyId, deptId, cycle, holdId, estimatedCost, providerId,
                                chargeSafety, poll.failureCategory(), poll.errorMessage());
                    }
                    // SUCCEEDED
                    Route route = findRoute(snap, routeId, row.getString("model_code"));
                    Target target = findTarget(snap, routeId, providerId);
                    GwPricingCalculator.MediaJobCost cost = GwPricingCalculator.calculateActualMediaJobCost(
                            route, target, poll.outputCount(), poll.outputDurationSec(), pricingSpec);
                    long billedLong = GwLedgerBridge.exactAmount(cost.billedNanoUsd());
                    long upstreamCostLong = GwLedgerBridge.exactAmount(cost.upstreamCostNanoUsd());

                    Future<GwMediaStorage.CacheResult> contentFuture = "LOCAL_CACHE".equals(storage.mode())
                            ? storage.downloadToCache(upProto, provider, upstreamTaskId,
                                    poll.upstreamContentUrl(), poll.inlineBase64(), poll.inlineMime())
                            : Future.succeededFuture(new GwMediaStorage.CacheResult(
                                    null, null, 0L, Instant.now().plusSeconds(storage.cacheTtlSeconds())));

                    return contentFuture.compose(cache ->
                            bridge.settleMediaHold(deptId, cycle, jobId, holdId, estimatedCost, billedLong, providerId, upstreamCostLong)
                                    .compose(settleTxId -> limits.settleOrReleaseMedia(keyId, deptId, cycle, estimatedCost, billedLong)
                                            .compose(ignored -> pool.preparedQuery("""
                                                    UPDATE gw_media_job SET status='SUCCEEDED', progress_pct=100,
                                                        output_count=?, output_duration_sec=?, billed_nano_usd=?,
                                                        upstream_cost_nano_usd=?, ledger_settle_tx_id=?,
                                                        content_path=?, content_mime=?, content_size_bytes=?,
                                                        upstream_content_url=?, content_expires_at=?,
                                                        updated_at=UTC_TIMESTAMP(3), completed_at=UTC_TIMESTAMP(3)
                                                    WHERE job_id=? AND status IN ('QUEUED','RUNNING')
                                                    """).execute(Tuple.from(new Object[]{
                                                            poll.outputCount(), poll.outputDurationSec(), billedLong,
                                                            upstreamCostLong, settleTxId,
                                                            cache.relativePath(), cache.mimeType(),
                                                            cache.relativePath() != null ? cache.sizeBytes() : null,
                                                            poll.upstreamContentUrl(),
                                                            LocalDateTime.ofInstant(cache.expiresAt(), ZoneOffset.UTC),
                                                            jobId}))
                                                    .compose(res -> res.rowCount() > 0 ? publishByJobId(jobId) : Future.succeededFuture()))))
                            .recover(err -> {
                                if (err instanceof GwProtocolException gpe && "CONTENT_UNAVAILABLE".equals(gpe.code)) {
                                    return failAndReleaseJob(jobId, keyId, deptId, cycle, holdId, estimatedCost, providerId,
                                            false, "CONTENT_UNAVAILABLE", gpe.getMessage());
                                }
                                return Future.failedFuture(err);
                            });
                })
                .recover(err -> {
                    LOG.warn("Polling error for media job {}", jobId, err);
                    return Future.succeededFuture();
                });
    }

    private Future<Void> failAndReleaseJob(String jobId, long keyId, long deptId, YearMonth cycle,
                                           Long holdId, long estimatedCost, long providerId,
                                           boolean chargeOnSafetyBlock, String category, String message) {
        String safeMsg = truncate(message, 500);
        if (chargeOnSafetyBlock) {
            return bridge.settleMediaHold(deptId, cycle, jobId, holdId, estimatedCost, estimatedCost, providerId, estimatedCost)
                    .compose(settleTxId -> limits.settleOrReleaseMedia(keyId, deptId, cycle, estimatedCost, estimatedCost)
                            .compose(ignored -> pool.preparedQuery("""
                                    UPDATE gw_media_job SET status='FAILED', failure_category=?, error_message=?,
                                        billed_nano_usd=?, upstream_cost_nano_usd=?, ledger_settle_tx_id=?,
                                        updated_at=UTC_TIMESTAMP(3), completed_at=UTC_TIMESTAMP(3)
                                    WHERE job_id=? AND status IN ('QUEUED','RUNNING')
                                    """).execute(Tuple.from(new Object[]{category, safeMsg, estimatedCost, estimatedCost, settleTxId, jobId}))
                                    .compose(res -> res.rowCount() > 0 ? publishByJobId(jobId) : Future.succeededFuture())));
        }
        return bridge.voidMediaHold(jobId, holdId, safeMsg)
                .compose(ignored -> limits.settleOrReleaseMedia(keyId, deptId, cycle, estimatedCost, 0L))
                .compose(ignored -> pool.preparedQuery("""
                        UPDATE gw_media_job SET status='FAILED', failure_category=?, error_message=?,
                            billed_nano_usd=0, upstream_cost_nano_usd=0,
                            updated_at=UTC_TIMESTAMP(3), completed_at=UTC_TIMESTAMP(3)
                        WHERE job_id=? AND status IN ('QUEUED','RUNNING')
                        """).execute(Tuple.from(new Object[]{category, safeMsg, jobId}))
                        .compose(res -> res.rowCount() > 0 ? publishByJobId(jobId) : Future.succeededFuture()));
    }

    private Future<Void> cancelAndReleaseJob(String jobId, long keyId, long deptId, YearMonth cycle,
                                             Long holdId, long estimatedCost) {
        return bridge.voidMediaHold(jobId, holdId, "Canceled")
                .compose(ignored -> limits.settleOrReleaseMedia(keyId, deptId, cycle, estimatedCost, 0L))
                .compose(ignored -> pool.preparedQuery("""
                        UPDATE gw_media_job SET status='CANCELED', billed_nano_usd=0, upstream_cost_nano_usd=0,
                            updated_at=UTC_TIMESTAMP(3), completed_at=UTC_TIMESTAMP(3)
                        WHERE job_id=? AND status IN ('QUEUED','RUNNING')
                        """).execute(Tuple.of(jobId))
                        .compose(res -> res.rowCount() > 0 ? publishByJobId(jobId) : Future.succeededFuture()));
    }

    private Future<Row> insertActiveJob(RoutingContext ctx, String jobId, Key key, String projectCode, Route route, Target target, Protocol inboundProtocol,
                                        CanonicalMediaJobRequest req, String upstreamTaskId,
                                        long estimatedNanoUsd, Long holdId) {
        String safeProject = projectCode == null ? "" : projectCode;
        return pool.preparedQuery("""
                INSERT INTO gw_media_job (
                    job_id, request_id, trace_id, virtual_key_id, owner_user_id, dept_id, project_code, route_id, provider_id,
                    route_type, inbound_protocol, upstream_protocol, model_code, upstream_model,
                    upstream_task_id, status, progress_pct, spec_json, estimated_cost_nano_usd,
                    ledger_hold_id, content_storage_mode, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED',0,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """).execute(Tuple.from(new Object[]{
                        jobId, TraceContext.persistenceRequestId(ctx.get("requestId")), ctx.get("traceId"), key.id(), key.ownerId(), key.deptId(), safeProject, route.id(), target.provider().id(),
                        route.type().name(), inboundProtocol.name(), target.provider().protocol().name(),
                        route.model(), target.model(), upstreamTaskId, req.toSpecJson(),
                        estimatedNanoUsd, holdId, storage.mode()}))
                .compose(ignored -> pool.preparedQuery("SELECT * FROM gw_media_job WHERE job_id = ?").execute(Tuple.of(jobId)))
                .map(rows -> rows.iterator().next());
    }

    private Future<Void> insertFailedJob(RoutingContext ctx, String jobId, Key key, String projectCode, Route route, Protocol inboundProtocol,
                                         CanonicalMediaJobRequest req, long estimatedNanoUsd, Long holdId,
                                         String category, String message) {
        String safeProject = projectCode == null ? "" : projectCode;
        return pool.preparedQuery("""
                INSERT INTO gw_media_job (
                    job_id, request_id, trace_id, virtual_key_id, owner_user_id, dept_id, project_code, route_id, provider_id,
                    route_type, inbound_protocol, upstream_protocol, model_code, upstream_model,
                    status, progress_pct, spec_json, failure_category, error_message,
                    estimated_cost_nano_usd, billed_nano_usd, upstream_cost_nano_usd, ledger_hold_id,
                    content_storage_mode, created_at, updated_at, completed_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'FAILED',0,?,?,?,?,0,0,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """).execute(Tuple.from(new Object[]{
                        jobId, TraceContext.persistenceRequestId(ctx.get("requestId")), ctx.get("traceId"), key.id(), key.ownerId(), key.deptId(), safeProject, route.id(), 0L,
                        route.type().name(), inboundProtocol.name(), inboundProtocol.name(),
                        route.model(), route.model(), req.toSpecJson(), category, truncate(message, 500),
                        estimatedNanoUsd, holdId, storage.mode()}))
                .compose(ignored -> publishByJobId(jobId))
                .recover(err -> {
                    LOG.warn("Failed to insert failed media job {}", jobId, err);
                    return Future.succeededFuture();
                });
    }

    private Future<Void> publishByJobId(String jobId) {
        return pool.preparedQuery("SELECT * FROM gw_media_job WHERE job_id = ?").execute(Tuple.of(jobId))
                .map(rows -> {
                    if (rows.iterator().hasNext()) GwMediaJobSupport.publishEvent(vertx, rows.iterator().next());
                    return null;
                });
    }

    private record ContentCaller(Key key, GwScope scope) {}

    private Future<ContentCaller> authenticateContentCaller(RoutingContext ctx) {
        GwConfigSnapshot snap = configuration.get();
        if (snap != null) {
            try {
                Key key = GwDataPlane.authenticate(ctx, snap, clientIps.resolve(ctx), Instant.now());
                if (key != null) return Future.succeededFuture(new ContentCaller(key, null));
            } catch (GwProtocolException failure) {
                return Future.failedFuture(failure);
            } catch (IllegalArgumentException ignored) {
                return Future.failedFuture(new GwProtocolException(400, "INVALID_REQUEST", "Invalid request parameters"));
            }
        }
        String auth = ctx.request().getHeader("Authorization");
        if (authCommands != null && auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = auth.substring(7).trim();
            if (token.startsWith("sk-hub-")) {
                return Future.failedFuture(new GwProtocolException(401, "INVALID_API_KEY", "Invalid or expired API key"));
            }
            return authCommands.authenticate(token).compose(identity -> {
                if (!identity.actor().permits("gw:media-job:read")) {
                    return Future.failedFuture(new GwProtocolException(403, "FORBIDDEN", "Missing gw:media-job:read permission"));
                }
                return GwScope.keys(pool, identity.actor()).map(scope -> new ContentCaller(null, scope));
            });
        }
        return Future.failedFuture(new GwProtocolException(401, "UNAUTHORIZED", "Valid virtual key or session token required"));
    }

    private static boolean keyBelongsToJob(Key key, Row row) {
        return key.id() == row.getLong("virtual_key_id") || key.ownerId() == row.getLong("owner_user_id");
    }

    private static Provider findProvider(GwConfigSnapshot snap, long providerId) {
        if (snap == null) return null;
        for (List<Target> list : snap.targets().values()) {
            for (Target t : list) {
                if (t.provider().id() == providerId) return t.provider();
            }
        }
        return null;
    }

    private static Route findRoute(GwConfigSnapshot snap, long routeId, String modelCode) {
        if (snap == null) return null;
        Route byCode = snap.routes().get(modelCode);
        if (byCode != null) return byCode;
        for (Route r : snap.routes().values()) {
            if (r.id() == routeId) return r;
        }
        return null;
    }

    private static Target findTarget(GwConfigSnapshot snap, long routeId, long providerId) {
        if (snap == null) return null;
        for (Target t : snap.targets().getOrDefault(routeId, List.of())) {
            if (t.provider().id() == providerId) return t;
        }
        return null;
    }

    private static JsonObject tryParseJson(Buffer buf) {
        if (buf == null || buf.length() == 0) return null;
        try { return buf.toJsonObject(); } catch (RuntimeException ignored) { return null; }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void respondJson(RoutingContext ctx, int status, JsonObject body) {
        if (!ctx.response().ended() && !ctx.response().closed()) {
            ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(body.toBuffer());
        }
    }

    private static void respondError(RoutingContext ctx, Protocol protocol, int status, String code, String message) {
        GwMetricsRegistry.rejected(ctx, code);
        respondJson(ctx, status, GwErrors.body(protocol, status, code, message));
    }

    private record UpstreamHttp(int status, Buffer body) {}
}
