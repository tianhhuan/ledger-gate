package io.adminplatform.extension.gateway;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.ModuleDescriptor;
import io.adminplatform.api.SseTicketService;
import io.adminplatform.api.TokenAuthenticator;
import io.adminplatform.api.UserLifecycle;
import io.adminplatform.infra.RedisScriptExecutor;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.http.HttpClient;
import io.vertx.ext.web.Router;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.client.WebClient;
import io.vertx.redis.client.Redis;
import io.vertx.sqlclient.Pool;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AiGatewayExtension implements AdminExtension {
    private static final Logger LOG = LoggerFactory.getLogger(AiGatewayExtension.class);
    private MessageConsumer<JsonObject> lifecycleConsumer;
    private MessageConsumer<Long> cooldownConsumer;
    private GwEpochService epochs;
    private WebClient web;
    private HttpClient upstream;
    private GwSnapshotManager snapshots;
    private GwDataPlane dataPlane;
    private GwUsageIngestionService ingestion;
    private final GwMetricsRegistry metrics = new GwMetricsRegistry();
    private Supplier<GwMetricsRegistry.Gauges> gauges;
    private byte[] metricsToken;
    private GwTrafficStream trafficStream;
    private GwSpendCacheRehydrator rehydrator;
    private GwMediaService mediaService;
    private GwAlertService alertService;
    private GwReconcileService reconcileService;
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
    private Map<String, Function<RoutingContext, Future<?>>> handlers = Map.of();

    @Override
    public ModuleDescriptor descriptor() {
        return new ModuleDescriptor("ai-gateway", "AI Gateway", "1.6.0",
                "Multi-protocol AI metering gateway", List.of("ledger"));
    }

    @Override
    public Map<String, Function<RoutingContext, Future<?>>> contractHandlers() {
        return handlers;
    }

    @Override
    public String enableFlag() {
        return "APP_AI_GATEWAY_EXTENSION_ENABLED";
    }

    @Override
    public void initialize(ExtensionContext context) {
        LedgerFacade ledger = context.getService(LedgerFacade.class).orElseThrow(() -> new IllegalStateException(
                "AiGatewayExtension requires LedgerFacade. Enable APP_LEDGER_EXTENSION_ENABLED=true."));
        Vertx vertx = context.getService(Vertx.class).orElseThrow();
        Pool pool = context.getService(Pool.class).orElseThrow();
        Redis redis = context.getService(Redis.class).orElseThrow();
        var crypto = new GwCryptoService(context.setting("APP_AI_GATEWAY_EXTENSION_MASTER_KEY").orElse(null));
        var clientIps = new GwClientIpResolver(context.setting(GwClientIpResolver.SETTING).orElse(""));
        String redisPrefix = context.setting("REDIS_KEY_PREFIX").orElse("");
        var scripts = new RedisScriptExecutor(redis, redisPrefix);
        epochs = new GwEpochService(vertx, redis, redisPrefix);
        web = WebClient.create(vertx);
        var bridge = new GwLedgerBridge(ledger);
        rehydrator = new GwSpendCacheRehydrator(pool, redis, redisPrefix, bridge);
        var analytics = new GwAnalytics(pool);
        trafficStream = new GwTrafficStream(vertx, pool, context.getService(SseTicketService.class).orElse(null));
        var concurrency = new GwConcurrencyLimiter(scripts,
                setting(context, "CONCURRENCY_LEASE_MS", 600_000), metrics);
        String token = context.setting("APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN").orElse("");
        metricsToken = token.isBlank() ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
        var limits = new GwRateLimitAndBudgetService(scripts, rehydrator::ensureForPreflight);
        var breaker = new GwCircuitBreaker(Math.toIntExact(setting(context, "CIRCUIT_FAILURE_THRESHOLD", 3)),
                setting(context, "CIRCUIT_COOLDOWN_MS", 30_000));
        upstream = vertx.createHttpClient();
        snapshots = new GwSnapshotManager(vertx, pool, crypto, bridge, epochs, setting(context, "SNAPSHOT_REFRESH_MS", 3_000));
        epochs.refreshLocallyWith(snapshots::refreshAfterWrite);
        int maxAttempts = Math.toIntExact(setting(context, "MAX_ATTEMPTS", 3));
        String storageMode = context.setting("APP_AI_GATEWAY_EXTENSION_MEDIA_STORAGE_MODE").orElse("LOCAL_CACHE");
        Path cacheDir = Path.of(context.setting("APP_AI_GATEWAY_EXTENSION_MEDIA_CACHE_DIR")
                .orElse(Path.of(System.getProperty("java.io.tmpdir"), "gw-media-cache").toString()));
        long cacheTtlSec = setting(context, "MEDIA_CACHE_TTL_SECONDS", 86_400);
        long pollIntervalMs = setting(context, "MEDIA_POLL_INTERVAL_MS", 3_000);
        long holdTtlSec = setting(context, "MEDIA_HOLD_TTL_SECONDS", 7_200);
        var mediaStorage = new GwMediaStorage(vertx, upstream, storageMode, cacheDir, cacheTtlSec);
        mediaService = new GwMediaService(vertx, pool, upstream, snapshots::snapshot, limits, concurrency, bridge, breaker,
                mediaStorage, context.getService(TokenAuthenticator.class).orElse(null), clientIps, maxAttempts, pollIntervalMs, holdTtlSec);
        var mediaJobs = new GwMediaJobs(vertx, pool, bridge, limits, mediaService);
        var cooldowns = new GwKeyCooldownTracker();
        cooldownConsumer = vertx.eventBus().consumer(GwKeyCooldownTracker.RESET, message -> {
            cooldowns.reset(message.body());
            message.reply(true);
        });
        var providers = new GwProviders(pool, web, crypto, epochs, cooldowns);
        var catalog = new GwCatalog(pool, snapshots::snapshot, cooldowns, breaker);
        var approvals = new GwApprovals(pool, redis, scripts, epochs, bridge);
        var projects = new GwProjects(pool, epochs);
        var billing = new GwBilling(pool, bridge);
        long reconcileIntervalMs = nonNegativeLong(context, "RECONCILE_INTERVAL_MS", 3_600_000L);
        long alertEvalIntervalMs = nonNegativeLong(context, "ALERT_EVAL_INTERVAL_MS", 60_000L);
        boolean webhookAllowPrivate = flag(context, "WEBHOOK_ALLOW_PRIVATE", false);
        long webhookTimeoutMs = setting(context, "WEBHOOK_TIMEOUT_MS", 5_000L);
        var webhookSender = new GwWebhookSender(vertx, web, webhookAllowPrivate, webhookTimeoutMs);
        var alertEvaluator = new GwAlertEvaluator(pool, bridge, rehydrator, snapshots::snapshot, cooldowns);
        alertService = new GwAlertService(vertx, pool, redis, scripts, crypto, webhookSender,
                alertEvaluator, alertEvalIntervalMs);
        reconcileService = new GwReconcileService(vertx, pool, redis, scripts, ledger,
                alertService, reconcileIntervalMs);
        handlers = handlers(providers, new GwProviderKeys(pool, providers, crypto, epochs, cooldowns, vertx), new GwRoutes(pool, epochs),
                new GwKeys(pool, epochs, rehydrator), new GwBudgets(pool, epochs, bridge),
                catalog, approvals, analytics, trafficStream, mediaJobs, projects, billing,
                alertService, reconcileService);
        var engine = new GwExecutionEngine(breaker, new GwFastPath(upstream),
                context.getService(CrossProtocolGatewayPipeline.class).orElseGet(() -> new GwCrossProtocolPipeline(upstream)),
                maxAttempts, cooldowns);
        dataPlane = new GwDataPlane(snapshots::snapshot, limits, engine, mediaService, clientIps, concurrency, metrics,
                setting(context, "MAX_BODY_BYTES", 16 * 1024 * 1024),
                setting(context, "MAX_AUDIO_BODY_BYTES", 25L * 1024 * 1024));
        ingestion = new GwUsageIngestionService(vertx, pool, scripts, bridge,
                Math.toIntExact(setting(context, "INGESTION_BATCH_SIZE", 200)),
                setting(context, "INGESTION_FLUSH_INTERVAL_MS", 1_000),
                Math.toIntExact(setting(context, "INGESTION_QUEUE_CAPACITY", 10_000)));
        dataPlane.tracing = ingestion.tracing = GwTracing.create();
        gauges = () -> {
            var loadedAt = snapshots.lastLoadedAt();
            var reconcile = reconcileService.lastRun();
            return new GwMetricsRegistry.Gauges(breaker.openCount(), cooldowns.coolingCount(), snapshots.loadedEpoch(),
                    loadedAt == null ? 0 : loadedAt.getEpochSecond(), ingestion.sqlQueueSize(), ingestion.redisQueueSize(),
                    reconcile.status(), reconcile.timestampSeconds(), cooldowns.modelCoolingCount());
        };
        lifecycleConsumer = vertx.eventBus().consumer(UserLifecycle.ADDRESS, message -> lifecycleChanged(pool, message.body()));
        LOG.info("AiGatewayExtension acquired LedgerFacade and registered {} control-plane operations", handlers.size());
    }

    private static long setting(ExtensionContext context, String name, long fallback) {
        String key = "APP_AI_GATEWAY_EXTENSION_" + name;
        long value = context.setting(key).map(Long::parseLong).orElse(fallback);
        if (value < 1) throw new IllegalArgumentException(key + " must be positive");
        return value;
    }

    private static long nonNegativeLong(ExtensionContext context, String name, long fallback) {
        String key = "APP_AI_GATEWAY_EXTENSION_" + name;
        long value = context.setting(key).map(Long::parseLong).orElse(fallback);
        if (value < 0) throw new IllegalArgumentException(key + " must be non-negative");
        return value;
    }

    private static boolean flag(ExtensionContext context, String name, boolean fallback) {
        String key = "APP_AI_GATEWAY_EXTENSION_" + name;
        return context.setting(key).map(raw -> {
            if ("true".equalsIgnoreCase(raw)) return true;
            if ("false".equalsIgnoreCase(raw)) return false;
            throw new IllegalArgumentException(key + " must be true or false");
        }).orElse(fallback);
    }

    @Override
    public void registerRootRoutes(Router rootRouter, ExtensionContext context) {
        rootRouter.get("/metrics").handler(ctx -> metrics.serve(ctx, metricsToken, gauges));
        dataPlane.register(rootRouter);
        snapshots.start();
        if (started.compareAndSet(false, true)) {
            if (ingestion != null) ingestion.start();
            if (trafficStream != null) trafficStream.start();
            if (mediaService != null) mediaService.start();
            if (alertService != null) alertService.start();
            if (reconcileService != null) reconcileService.start();
            LOG.info("AiGatewayExtension mounted /v1 and /v1beta routes and started configuration refresh and media polling");
            if (rehydrator != null) {
                rehydrator.rehydrateStartup(YearMonth.now(ZoneOffset.UTC)).onFailure(failure ->
                        LoggerFactory.getLogger(AiGatewayExtension.class).warn("Startup spend cache rehydration failed", failure));
            }
        }
    }

    private static Map<String, Function<RoutingContext, Future<?>>> handlers(
            GwProviders providers, GwProviderKeys providerKeys, GwRoutes routes, GwKeys keys, GwBudgets budgets,
            GwCatalog catalog, GwApprovals approvals, GwAnalytics analytics, GwTrafficStream trafficStream,
            GwMediaJobs mediaJobs, GwProjects projects, GwBilling billing,
            GwAlertService alertService, GwReconcileService reconcileService) {
        Map<String, Function<RoutingContext, Future<?>>> operations = Map.ofEntries(
                Map.entry("gwListProviders", all(providers::list)),
                Map.entry("gwGetProvider", all(providers::get)),
                Map.entry("gwCreateProvider", all(providers::create)),
                Map.entry("gwUpdateProvider", all(providers::update)),
                Map.entry("gwDeleteProvider", all(providers::delete)),
                Map.entry("gwTestProvider", all(providers::test)),
                Map.entry("discoverGwProviderModels", all(providers::discoverModels)),
                Map.entry("listGwProviderKeys", all(providerKeys::list)),
                Map.entry("createGwProviderKey", all(providerKeys::create)),
                Map.entry("updateGwProviderKey", all(providerKeys::update)),
                Map.entry("deleteGwProviderKey", all(providerKeys::delete)),
                Map.entry("testGwProviderKey", all(providerKeys::test)),
                Map.entry("resetGwProviderKeyCooldown", all(providerKeys::resetCooldown)),
                Map.entry("gwListRoutes", all(routes::list)),
                Map.entry("gwGetRoute", all(routes::get)),
                Map.entry("gwCreateRoute", all(routes::create)),
                Map.entry("gwUpdateRoute", all(routes::update)),
                Map.entry("gwDeleteRoute", all(routes::delete)),
                Map.entry("gwListKeys", keys::list),
                Map.entry("gwGetKey", keys::get),
                Map.entry("gwCreateKey", keys::create),
                Map.entry("gwUpdateKey", keys::update),
                Map.entry("gwDeleteKey", keys::delete),
                Map.entry("gwRotateKey", keys::rotate),
                Map.entry("gwRevokeSecondaryVirtualKey", keys::revokeSecondary),
                Map.entry("gwRevokeKey", keys::revoke),
                Map.entry("gwTransferKey", keys::transfer),
                Map.entry("gwListBudgets", budgets::list),
                Map.entry("gwUpdateDeptBudget", budgets::update),
                Map.entry("gwTopUpDeptBudget", budgets::topUp),
                Map.entry("gwGetSelfKeyTemplate", budgets::template),
                Map.entry("listGwCatalogModels", catalog::listModels),
                Map.entry("listGwApprovals", approvals::list),
                Map.entry("createGwApproval", approvals::create),
                Map.entry("getGwApproval", approvals::get),
                Map.entry("cancelGwApproval", approvals::cancel),
                Map.entry("approveGwApproval", approvals::approve),
                Map.entry("rejectGwApproval", approvals::reject),
                Map.entry("gwGetAnalyticsOverview", analytics::overview),
                Map.entry("gwGetAnalyticsTimeseries", analytics::timeseries),
                Map.entry("gwGetAnalyticsBreakdown", analytics::breakdown),
                Map.entry("gwListUsageLogs", analytics::usageLogs),
                Map.entry("gwListMediaJobs", mediaJobs::list),
                Map.entry("gwGetMediaJob", mediaJobs::get),
                Map.entry("gwCancelMediaJob", mediaJobs::cancel),
                Map.entry("gwIssueMonitorTicket", trafficStream::issueTicket),
                Map.entry("gwStreamTraffic", trafficStream::openStream),
                Map.entry("gwListProjects", projects::list),
                Map.entry("gwGetProject", projects::get),
                Map.entry("gwCreateProject", projects::create),
                Map.entry("gwUpdateProject", projects::update),
                Map.entry("gwDeleteProject", projects::delete),
                Map.entry("gwBillingAllocation", billing::allocation),
                Map.entry("gwExportBillingSummaryCsv", billing::summaryCsv),
                Map.entry("gwExportBillingDetailsCsv", billing::detailsCsv),
                Map.entry("gwListAlertRules", alertService::listRules),
                Map.entry("gwCreateAlertRule", alertService::createRule),
                Map.entry("gwUpdateAlertRule", alertService::updateRule),
                Map.entry("gwDeleteAlertRule", alertService::deleteRule),
                Map.entry("gwTestAlertRuleWebhook", alertService::testWebhook),
                Map.entry("gwListAlertEvents", alertService::listEvents),
                Map.entry("gwUpdateAlertEventStatus", alertService::updateEventStatus),
                Map.entry("gwEvaluateAlerts", alertService::evaluateManual),
                Map.entry("gwListReconcileRuns", all(reconcileService::listRuns)),
                Map.entry("gwTriggerReconcileRun", all(reconcileService::triggerManual)));
        return operations.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                entry -> ctx -> Future.succeededFuture(ctx)
                        .compose(request -> entry.getValue().apply(request).map(value -> (Object) value))
                        .recover(GwBudgets::mapFailure)));
    }

    private static Function<RoutingContext, Future<?>> all(Function<RoutingContext, Future<?>> handler) {
        return ctx -> {
            GwScope.requireAll(GwHttpSupport.actor(ctx));
            return handler.apply(ctx);
        };
    }

    private void lifecycleChanged(Pool pool, JsonObject event) {
        String kind = event.getString("eventType");
        String userId = event.getString("userId");
        if (userId == null) return;
        io.vertx.core.Future<?> update;
        if (UserLifecycle.USER_DISABLED.equals(kind) || UserLifecycle.USER_DELETED.equals(kind)) {
            update = pool.preparedQuery("UPDATE gw_virtual_key SET status='REVOKED'," + GwKeys.CLEAR_SECONDARY
                    + ",updated_at=UTC_TIMESTAMP(3) WHERE owner_user_id=? AND key_type='PERSONAL'"
                    + " AND (status<>'REVOKED' OR secondary_key_hash IS NOT NULL OR secondary_key_prefix IS NOT NULL"
                    + " OR secondary_key_expires_at IS NOT NULL)").execute(io.vertx.sqlclient.Tuple.of(Long.parseLong(userId)));
        } else if (UserLifecycle.USER_DEPT_CHANGED.equals(kind)) {
            String deptId = event.getString("newDeptId");
            if (deptId == null) {
                update = io.vertx.core.Future.failedFuture("Department change has no new department");
            } else {
                long newDeptId = Long.parseLong(deptId);
                update = pool.preparedQuery("""
                        UPDATE gw_virtual_key k
                        SET k.dept_id = ?,
                            k.project_code = CASE
                                WHEN k.project_code = '' THEN ''
                                WHEN EXISTS (
                                    SELECT 1 FROM gw_project p
                                    WHERE p.project_code COLLATE utf8mb4_0900_bin = k.project_code AND p.dept_id = ?
                                ) THEN k.project_code
                                ELSE ''
                            END,
                            k.updated_at = UTC_TIMESTAMP(3)
                        WHERE k.owner_user_id = ? AND k.key_type = 'PERSONAL'
                        """).execute(io.vertx.sqlclient.Tuple.of(newDeptId, newDeptId, Long.parseLong(userId)));
            }
        } else return;
        update.compose(result -> epochs.changed("user-lifecycle:" + kind)).onFailure(failure ->
                LoggerFactory.getLogger(AiGatewayExtension.class).error("Could not synchronize gateway keys for user {}", userId, failure));
    }

    @Override
    public io.vertx.core.Future<Void> stop() {
        if (reconcileService != null) reconcileService.stop();
        if (alertService != null) alertService.stop();
        if (mediaService != null) mediaService.stop();
        if (web != null) web.close();
        return Future.join(
                ingestion == null ? Future.succeededFuture() : ingestion.stop(),
                trafficStream == null ? Future.succeededFuture() : trafficStream.stop(),
                snapshots == null ? Future.succeededFuture() : snapshots.stop(),
                upstream == null ? Future.succeededFuture() : upstream.close(),
                cooldownConsumer == null ? Future.succeededFuture() : cooldownConsumer.unregister(),
                lifecycleConsumer == null ? Future.succeededFuture() : lifecycleConsumer.unregister())
                .onComplete(ignored -> {
                    if (dataPlane != null && dataPlane.tracing != null) dataPlane.tracing.stop();
                }).mapEmpty();
    }
}
