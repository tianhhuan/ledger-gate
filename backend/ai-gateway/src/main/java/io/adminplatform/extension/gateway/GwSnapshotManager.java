package io.adminplatform.extension.gateway;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.LoggerFactory;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GwSnapshotManager {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(GwSnapshotManager.class);
    private final Vertx vertx;
    private final Context refreshContext;
    private final Pool pool;
    private final GwCryptoService crypto;
    private final GwLedgerBridge ledger;
    private final GwEpochService epochs;
    private final AtomicReference<GwConfigSnapshot> current = new AtomicReference<>();
    private final long refreshMs;
    private MessageConsumer<JsonObject> consumer;
    private long timer;
    // Refresh state belongs to refreshContext.
    private boolean busy;
    private boolean pending;
    private List<Promise<Void>> nextRefresh = new ArrayList<>();
    private volatile boolean stopped;
    private final Promise<Void> stoppedRefreshing = Promise.promise();
    private String epoch;
    private volatile long loadedEpoch;
    private volatile Instant lastLoadedAt;

    long loadedEpoch() { return loadedEpoch; }

    Instant lastLoadedAt() { return lastLoadedAt; }

    GwSnapshotManager(Vertx vertx, Pool pool, GwCryptoService crypto, GwLedgerBridge ledger,
                      GwEpochService epochs, long refreshMs) {
        this.vertx = vertx;
        this.refreshContext = vertx.getOrCreateContext();
        this.pool = pool;
        this.crypto = crypto;
        this.ledger = ledger;
        this.epochs = epochs;
        this.refreshMs = refreshMs;
    }

    void start() {
        refreshContext.runOnContext(ignored -> {
            if (stopped || consumer != null) return;
            consumer = vertx.eventBus().consumer(GwEpochService.CHANGED, message -> {
                if (!epochs.isLocal(message.body())) schedule(true);
            });
            timer = vertx.setPeriodic(refreshMs, tick -> schedule(false));
            schedule(true);
        });
    }

    GwConfigSnapshot snapshot() { return current.get(); }

    Future<Void> refreshAfterWrite() {
        Promise<Void> complete = Promise.promise();
        refreshContext.runOnContext(ignored -> {
            if (stopped) complete.fail("Gateway snapshot manager is stopped");
            else {
                nextRefresh.add(complete);
                refresh(true);
            }
        });
        return complete.future();
    }

    private void schedule(boolean force) {
        refreshContext.runOnContext(ignored -> refresh(force));
    }

    private void refresh(boolean force) {
        if (stopped) return;
        if (busy) {
            pending |= force;
            return;
        }
        busy = true;
        // Writes arriving during a load wait for a new read started after their commit.
        List<Promise<Void>> waiting = nextRefresh;
        nextRefresh = new ArrayList<>();
        YearMonth month = YearMonth.now(ZoneOffset.UTC);
        Future<String> observedEpoch = epochs.current();
        if (force) observedEpoch = observedEpoch.recover(failure -> Future.succeededFuture(null));
        observedEpoch.compose(observed -> {
            GwConfigSnapshot old = current.get();
            if (!force && observed.equals(epoch) && old != null && month.equals(old.month())) {
                return Future.succeededFuture();
            }
            return load(month).onSuccess(snapshot -> {
                if (!stopped) {
                    current.set(snapshot);
                    epoch = observed;
                    if (observed != null) loadedEpoch = Long.parseLong(observed);
                    lastLoadedAt = Instant.now();
                }
            }).<Void>mapEmpty();
        }).onComplete(result -> {
            busy = false;
            if (stopped) {
                waiting.forEach(promise -> promise.fail("Gateway snapshot manager is stopped"));
                stoppedRefreshing.tryComplete();
                return;
            }
            waiting.forEach(promise -> promise.handle(result));
            if (result.failed() && waiting.isEmpty()) LOG.warn("Gateway snapshot refresh failed", result.cause());
            if (pending) {
                pending = false;
                refresh(true);
            }
        });
    }

    private Future<GwConfigSnapshot> load(YearMonth month) {
        return pool.withTransaction(db -> {
            var rows = new ArrayList<RowSet<Row>>();
            Future<Void> read = Future.succeededFuture();
            for (String query : List.of(
                    "SELECT * FROM gw_provider WHERE enabled=1",
                    "SELECT * FROM gw_model_route WHERE enabled=1",
                    "SELECT * FROM gw_route_target WHERE enabled=1 ORDER BY priority,id",
                    "SELECT * FROM gw_virtual_key",
                    "SELECT * FROM gw_dept_quota_policy WHERE enabled=1",
                    """
                    SELECT DISTINCT d.id FROM sys_dept d JOIN gw_virtual_key k ON k.dept_id=d.id
                    WHERE d.enabled=1 AND k.status='ACTIVE' AND (k.expires_at IS NULL OR k.expires_at>UTC_TIMESTAMP(3))
                    """,
                    """
                    SELECT k.* FROM gw_provider_key k JOIN gw_provider p ON p.id=k.provider_id
                    WHERE k.enabled=1 AND p.enabled=1 ORDER BY k.priority,k.id
                    """,
                    "SELECT DISTINCT provider_id FROM gw_provider_key",
                    "SELECT id, project_code, dept_id, status, max_concurrent_requests FROM gw_project")) {
                read = read.compose(ignored -> db.query(query).execute().map(result -> {
                    rows.add(result);
                    return null;
                }));
            }
            return read.map(rows);
        }).compose(rows -> vertx.executeBlocking(() -> build(rows), false))
                .compose(loaded -> {
                    var distinctDepts = loaded.deptIds().stream().distinct().toList();
                    var limits = new HashMap<Long, String>();
                    // Load sequentially so constrained connection pools (e.g. maxSize=1) never starve or interleave.
                    Future<Void> chain = Future.succeededFuture();
                    for (Long id : distinctDepts) {
                        chain = chain.compose(ignored -> {
                            if (stopped) return Future.succeededFuture();
                            return ledger.getDeptMonthlySnapshot(id, month).map(snapshot -> {
                                limits.put(id, snapshot.budgetLimitNanoUsd());
                                return (Void) null;
                            });
                        });
                    }
                    return chain.map(ignored -> new GwConfigSnapshot(
                            month, loaded.routes(), loaded.targets(), loaded.keys(), loaded.policies(),
                            Map.copyOf(limits), loaded.projects(), loaded.providers(), loaded.secondaryKeys()));
                });
    }

    private Loaded build(List<RowSet<Row>> rows) {
        var providerKeys = new HashMap<Long, List<ProviderKey>>();
        for (Row row : rows.get(6)) {
            providerKeys.computeIfAbsent(row.getLong("provider_id"), ignored -> new ArrayList<>())
                    .add(new ProviderKey(row.getLong("id"), row.getString("label"),
                            crypto.decrypt(row.getString("api_key_ciphertext"), row.getString("api_key_iv")),
                            row.getInteger("priority"), row.getInteger("weight")));
        }
        var configuredPools = new java.util.HashSet<Long>();
        for (Row row : rows.get(7)) configuredPools.add(row.getLong("provider_id"));

        var providers = new HashMap<Long, Provider>();
        for (Row row : rows.get(0)) {
            var headers = new HashMap<String, String>();
            row.getJsonObject("default_headers_json").forEach(entry -> headers.put(entry.getKey(), (String) entry.getValue()));
            long id = row.getLong("id");
            String legacyKey = crypto.decrypt(row.getString("api_key_ciphertext"), row.getString("api_key_iv"));
            var keys = configuredPools.contains(id) ? List.copyOf(providerKeys.getOrDefault(id, List.of()))
                    : List.of(new ProviderKey(-id, "Default", legacyKey, 10, 100));
            providers.put(id, new Provider(id, Protocol.valueOf(row.getString("protocol")),
                    row.getString("base_url").replaceFirst("/+$", ""),
                    legacyKey, Map.copyOf(headers),
                    row.getBoolean("inject_stream_usage"), Boolean.TRUE.equals(row.getBoolean("charge_on_safety_block")),
                    row.getInteger("timeout_ms"), row.getBoolean("supports_responses_api"), keys,
                    Vendor.from(row.getString("vendor"))));
        }
        var routes = new HashMap<String, Route>();
        var byId = new HashMap<Long, Route>();
        for (Row row : rows.get(1)) {
            Integer maxTokens = row.getInteger("default_max_tokens");
            var route = new Route(row.getLong("id"), row.getString("model_code"), row.getString("display_name"),
                    RouteType.valueOf(row.getString("route_type")), maxTokens == null ? 4096 : maxTokens,
                    GwPricingCalculator.routePrice(row.getString("pricing_mode"),
                            row.getLong("input_price_nano_usd"), row.getLong("output_price_nano_usd"),
                            row.getLong("reasoning_price_nano_usd"), row.getLong("cache_read_price_nano_usd"),
                            row.getLong("cache_write_price_nano_usd"), row.getJsonObject("pricing_config_json")),
                    RoutingStrategy.valueOf(row.getString("routing_strategy")), row.getInteger("sticky_ttl_sec"),
                    row.getString("description"), row.getJsonObject("capabilities_json"), row.getInteger("context_window"),
                    row.getInteger("max_output_tokens"), row.getBoolean("catalog_visible"));
            routes.put(route.model(), route);
            byId.put(route.id(), route);
        }
        var targets = new HashMap<Long, List<Target>>();
        for (Row row : rows.get(2)) {
            var route = byId.get(row.getLong("route_id"));
            var provider = providers.get(row.getLong("provider_id"));
            if (route == null || provider == null) continue;
            targets.computeIfAbsent(route.id(), id -> new ArrayList<>()).add(new Target(row.getLong("id"), provider,
                    row.getString("upstream_model"), row.getInteger("priority"), row.getInteger("weight"),
                    route.price().override(row.getJsonObject("upstream_pricing_override_json")),
                    row.getJsonObject("upstream_params_json")));
        }
        targets.replaceAll((id, list) -> List.copyOf(list));
        var keys = new HashMap<String, Key>();
        var secondaryKeys = new HashMap<String, Key>();
        for (Row row : rows.get(3)) {
            var expires = row.getLocalDateTime("expires_at");
            var models = new java.util.HashSet<String>();
            row.getJsonArray("allowed_models_json").forEach(model -> models.add((String) model));
            var routeTypes = EnumSet.noneOf(RouteType.class);
            row.getJsonArray("allowed_route_types_json").forEach(type -> routeTypes.add(RouteType.valueOf((String) type)));
            var cidrs = row.getJsonArray("allowed_cidrs_json").stream().map(value -> GwCidr.parse((String) value)).toList();
            String secondaryHash = row.getString("secondary_key_hash");
            var secondaryExpiry = row.getLocalDateTime("secondary_key_expires_at");
            var key = new Key(row.getLong("id"), row.getLong("owner_user_id"),
                    row.getLong("dept_id"), java.util.Set.copyOf(models), row.getString("status"),
                    expires == null ? null : expires.toInstant(ZoneOffset.UTC), row.getInteger("rpm_limit"),
                    row.getInteger("tpm_limit"), row.getInteger("max_concurrent_jobs"),
                    row.getLong("monthly_quota_nano_usd"), row.getLong("total_quota_nano_usd"),
                    row.getString("project_code"), Boolean.TRUE.equals(row.getBoolean("allow_project_override")),
                    routeTypes, cidrs, row.getInteger("max_concurrent_requests"), secondaryHash,
                    secondaryExpiry == null ? null : secondaryExpiry.toInstant(ZoneOffset.UTC));
            keys.put(row.getString("key_hash"), key);
            if (secondaryHash != null) secondaryKeys.put(secondaryHash, key);
        }
        var projects = new HashMap<String, Project>();
        for (Row row : rows.get(8)) {
            String code = row.getString("project_code");
            projects.put(code, new Project(row.getLong("id"), code, row.getLong("dept_id"), row.getString("status"),
                    row.getInteger("max_concurrent_requests")));
        }
        var policies = new HashMap<Long, DeptPolicy>();
        var deptIds = new ArrayList<Long>();
        for (Row row : rows.get(4)) {
            policies.put(row.getLong("dept_id"), new DeptPolicy(row.getLong("monthly_budget_nano_usd"),
                    row.getInteger("warn_threshold_pct"), GwKeyTemplates.from(row)));
        }
        for (Row row : rows.get(5)) deptIds.add(row.getLong("id"));
        return new Loaded(Map.copyOf(routes), Map.copyOf(targets), Map.copyOf(keys),
                Map.copyOf(policies), List.copyOf(deptIds), Map.copyOf(projects), Map.copyOf(providers), Map.copyOf(secondaryKeys));
    }

    Future<Void> stop() {
        Promise<Void> stoppedConsumer = Promise.promise();
        refreshContext.runOnContext(ignored -> {
            stopped = true;
            nextRefresh.forEach(promise -> promise.fail("Gateway snapshot manager is stopped"));
            nextRefresh.clear();
            if (!busy) stoppedRefreshing.tryComplete();
            if (consumer == null) {
                stoppedConsumer.complete();
            } else {
                vertx.cancelTimer(timer);
                consumer.unregister().onComplete(stoppedConsumer);
            }
        });
        return Future.join(stoppedConsumer.future(), stoppedRefreshing.future()).mapEmpty();
    }

    private record Loaded(Map<String, Route> routes, Map<Long, List<Target>> targets, Map<String, Key> keys,
                          Map<Long, DeptPolicy> policies, List<Long> deptIds, Map<String, Project> projects,
                          Map<Long, Provider> providers, Map<String, Key> secondaryKeys) {}
}
