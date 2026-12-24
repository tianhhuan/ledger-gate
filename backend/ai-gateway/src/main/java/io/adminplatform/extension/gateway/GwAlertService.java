package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwAlertService {
    private static final Logger LOG = LoggerFactory.getLogger(GwAlertService.class);
    private static final Set<String> RULE_TYPES = Set.of(
            "DEPT_BUDGET_RATIO", "PROJECT_BUDGET_RATIO", "KEY_QUOTA_RATIO", "PROVIDER_HEALTH", "RECONCILE_MISMATCH");
    private static final Set<String> SEVERITIES = Set.of("INFO", "WARNING", "CRITICAL");
    private static final String LOCK_TTL_MS = "60000";
    private static final int MAX_URL_ENC_BYTES = 1024;
    private static final int MAX_SECRET_ENC_BYTES = 512;
    private static final int MAX_ERROR_LEN = 500;

    private final Vertx vertx;
    private final Pool pool;
    private final Redis redis;
    private final RedisScriptExecutor scripts;
    private final GwCryptoService crypto;
    private final GwWebhookSender webhookSender;
    private final GwAlertEvaluator evaluator;
    private final long evalIntervalMs;

    private long timerId = -1L;
    private volatile boolean stopped;

    GwAlertService(Vertx vertx, Pool pool, Redis redis, String redisPrefix, GwCryptoService crypto,
                   GwWebhookSender webhookSender, GwAlertEvaluator evaluator, long evalIntervalMs) {
        this(vertx, pool, redis, new RedisScriptExecutor(redis, redisPrefix), crypto, webhookSender, evaluator, evalIntervalMs);
    }

    GwAlertService(Vertx vertx, Pool pool, Redis redis, RedisScriptExecutor scripts, GwCryptoService crypto,
                   GwWebhookSender webhookSender, GwAlertEvaluator evaluator, long evalIntervalMs) {
        this.vertx = vertx;
        this.pool = pool;
        this.redis = redis;
        this.scripts = scripts;
        this.crypto = crypto;
        this.webhookSender = webhookSender;
        this.evaluator = evaluator;
        this.evalIntervalMs = evalIntervalMs;
    }

    void start() {
        stopped = false;
        if (evalIntervalMs > 0) {
            timerId = vertx.setPeriodic(evalIntervalMs, ignored -> runScheduledEvaluation());
        }
    }

    void stop() {
        stopped = true;
        if (timerId != -1L) {
            vertx.cancelTimer(timerId);
            timerId = -1L;
        }
    }

    private void runScheduledEvaluation() {
        if (stopped) return;
        evaluateInternal(null, false).onFailure(failure -> {
            if (!stopped) LOG.warn("Scheduled alert evaluation failed", failure);
        });
    }

    Future<JsonObject> listRules(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        long pageNum = ((Number) params.getOrDefault("page", 1)).longValue();
        int pageSize = ((Number) params.getOrDefault("size", 20)).intValue();
        PageQuery page = new PageQuery(pageNum, pageSize, null, null, params);
        String ruleType = (String) params.get("ruleType");
        Boolean enabled = (Boolean) params.get("enabled");
        String deptFilter = (String) params.get("deptId");

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            var filter = new Filter();
            if (scope.kind() != DataScope.ALL) {
                scope.filterDepartments(filter, "dept_id");
            }
            if (ruleType != null) filter.where("rule_type=?", ruleType);
            if (enabled != null) filter.where("enabled=?", enabled ? 1 : 0);
            if (deptFilter != null) filter.where("dept_id=?", id(deptFilter, "deptId"));
            return filter.page(pool, page, "gw_alert_rule", "id DESC", row -> Future.succeededFuture(ruleView(row)));
        });
    }

    Future<JsonObject> createRule(RoutingContext ctx) {
        JsonObject body = body(ctx);
        String name = trimNonBlank(body.getString("name"), "name", 128);
        String ruleType = requireRuleType(body.getString("ruleType"));
        String severity = requireSeverity(body.getString("severity", "WARNING"));
        boolean enabled = body.getBoolean("enabled", true);
        Long deptId = nullableId(body.getString("deptId"), "deptId");
        String projectCode = normalizeProjectCode(body.getString("projectCode"));
        Long virtualKeyId = nullableId(body.getString("virtualKeyId"), "virtualKeyId");
        Long providerId = nullableId(body.getString("providerId"), "providerId");
        Integer thresholdPercent = normalizeThreshold(ruleType, body.getInteger("thresholdPercent"), true);
        int minSampleCount = body.getInteger("minSampleCount", 10);
        if (minSampleCount < 1) throw ApiException.invalid("minSampleCount", "minSampleCount must be >= 1");
        int cooldownSec = body.getInteger("cooldownSec", 3600);
        if (cooldownSec < 0) throw ApiException.invalid("cooldownSec", "cooldownSec must be >= 0");

        String rawUrl = body.getString("webhookUrl");
        String rawSecret = body.getString("webhookSecret");
        boolean hasUrl = rawUrl != null && !rawUrl.isEmpty();
        if (!hasUrl && rawSecret != null && !rawSecret.isEmpty()) {
            throw ApiException.invalid("webhookSecret", "webhookSecret requires webhookUrl");
        }
        Future<Void> ssrfCheck = hasUrl ? webhookSender.validateTargetUrl(rawUrl).mapEmpty() : Future.succeededFuture();
        Actor actor = actor(ctx);

        return ssrfCheck.compose(ignored -> {
            Buffer urlEnc = hasUrl ? GwWebhookSender.encryptPacked(crypto, rawUrl.trim(), "webhookUrl", MAX_URL_ENC_BYTES) : null;
            String urlMasked = hasUrl ? GwWebhookSender.maskUrl(rawUrl.trim()) : null;
            Integer keyVersion = hasUrl ? 1 : null;
            Buffer secretEnc = (hasUrl && rawSecret != null && !rawSecret.isEmpty())
                    ? GwWebhookSender.encryptPacked(crypto, rawSecret, "webhookSecret", MAX_SECRET_ENC_BYTES)
                    : null;

            return pool.withTransaction(conn -> GwScope.keys(conn, actor)
                    .compose(scope -> validateTargetScopeAndRefs(conn, scope, ruleType, deptId, projectCode, virtualKeyId, providerId)
                            .compose(refs -> sql(conn, """
                                    INSERT INTO gw_alert_rule
                                      (name, rule_type, severity, enabled, dept_id, project_code, virtual_key_id, provider_id,
                                       threshold_percent, min_sample_count, cooldown_sec,
                                       webhook_url_enc, webhook_url_masked, webhook_secret_enc, webhook_key_version,
                                       created_by, created_at, updated_at)
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                                    """, name, ruleType, severity, enabled ? 1 : 0, refs.deptId(),
                                    refs.projectCode() == null ? "" : refs.projectCode(),
                                    refs.virtualKeyId(), refs.providerId(),
                                    thresholdPercent, minSampleCount, cooldownSec,
                                    urlEnc, urlMasked, secretEnc, keyVersion, scope.userId()))
                            .compose(insert -> requireRow(conn, "SELECT * FROM gw_alert_rule WHERE id=?",
                                    insert.property(MySQLClient.LAST_INSERTED_ID)))
                            .map(GwAlertService::ruleView)));
        });
    }

    Future<JsonObject> updateRule(RoutingContext ctx) {
        long ruleId = id(ctx.pathParam("ruleId"), "ruleId");
        JsonObject body = body(ctx);
        if (body == null || body.isEmpty()) {
            throw ApiException.invalid("body", "At least one updatable property must be provided");
        }
        String newName = body.containsKey("name") ? trimNonBlank(body.getString("name"), "name", 128) : null;
        String newRuleType = body.containsKey("ruleType") ? requireRuleType(body.getString("ruleType")) : null;
        String newSeverity = body.containsKey("severity") ? requireSeverity(body.getString("severity")) : null;
        Boolean newEnabled = body.containsKey("enabled") ? body.getBoolean("enabled") : null;
        if (body.containsKey("minSampleCount") && (body.getInteger("minSampleCount") == null || body.getInteger("minSampleCount") < 1)) {
            throw ApiException.invalid("minSampleCount", "minSampleCount must be >= 1");
        }
        if (body.containsKey("cooldownSec") && (body.getInteger("cooldownSec") == null || body.getInteger("cooldownSec") < 0)) {
            throw ApiException.invalid("cooldownSec", "cooldownSec must be >= 0");
        }
        String rawUrl = body.getString("webhookUrl");
        boolean updatingUrl = rawUrl != null && !rawUrl.isEmpty();
        boolean clearingUrl = rawUrl != null && rawUrl.isEmpty();
        String rawSecret = body.getString("webhookSecret");
        boolean clearSecret = Boolean.TRUE.equals(body.getBoolean("clearWebhookSecret"));

        Future<Void> ssrfCheck = updatingUrl ? webhookSender.validateTargetUrl(rawUrl).mapEmpty() : Future.succeededFuture();
        Actor actor = actor(ctx);

        return ssrfCheck.compose(ignored -> pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> requireRow(conn, "SELECT * FROM gw_alert_rule WHERE id=? FOR UPDATE", ruleId)
                        .compose(existing -> {
                            requireRuleManageAccess(scope, existing.getLong("dept_id"));

                            String effName = newName != null ? newName : existing.getString("name");
                            String effRuleType = newRuleType != null ? newRuleType : existing.getString("rule_type");
                            String effSeverity = newSeverity != null ? newSeverity : existing.getString("severity");
                            boolean effEnabled = newEnabled != null ? newEnabled : boolVal(existing, "enabled");

                            Long effDeptId = body.containsKey("deptId")
                                    ? nullableId(body.getString("deptId"), "deptId")
                                    : existing.getLong("dept_id");
                            String existingProject = existing.getString("project_code");
                            String effProjectCode = body.containsKey("projectCode")
                                    ? normalizeProjectCode(body.getString("projectCode"))
                                    : (existingProject == null || existingProject.isEmpty() ? null : existingProject);
                            Long effVirtualKeyId = body.containsKey("virtualKeyId")
                                    ? nullableId(body.getString("virtualKeyId"), "virtualKeyId")
                                    : existing.getLong("virtual_key_id");
                            Long effProviderId = body.containsKey("providerId")
                                    ? nullableId(body.getString("providerId"), "providerId")
                                    : existing.getLong("provider_id");

                            Integer rawThreshold = body.containsKey("thresholdPercent")
                                    ? body.getInteger("thresholdPercent")
                                    : nullableInt(existing, "threshold_percent");
                            Integer effThreshold = normalizeThreshold(effRuleType, rawThreshold, true);

                            int effMinSample = body.containsKey("minSampleCount")
                                    ? body.getInteger("minSampleCount")
                                    : nullableInt(existing, "min_sample_count");
                            int effCooldown = body.containsKey("cooldownSec")
                                    ? body.getInteger("cooldownSec")
                                    : nullableInt(existing, "cooldown_sec");

                            Buffer effUrlEnc;
                            String effUrlMasked;
                            Integer effKeyVer;
                            if (updatingUrl) {
                                effUrlEnc = GwWebhookSender.encryptPacked(crypto, rawUrl.trim(), "webhookUrl", MAX_URL_ENC_BYTES);
                                effUrlMasked = GwWebhookSender.maskUrl(rawUrl.trim());
                                effKeyVer = 1;
                            } else if (clearingUrl) {
                                effUrlEnc = null;
                                effUrlMasked = null;
                                effKeyVer = null;
                            } else {
                                effUrlEnc = existing.getBuffer("webhook_url_enc");
                                effUrlMasked = existing.getString("webhook_url_masked");
                                effKeyVer = nullableInt(existing, "webhook_key_version");
                            }

                            Buffer effSecretEnc;
                            if (clearingUrl || clearSecret) {
                                effSecretEnc = null;
                            } else if (rawSecret != null && !rawSecret.isEmpty()) {
                                if (effUrlEnc == null || effUrlEnc.length() == 0) {
                                    throw ApiException.invalid("webhookSecret", "webhookSecret requires webhookUrl");
                                }
                                effSecretEnc = GwWebhookSender.encryptPacked(crypto, rawSecret, "webhookSecret", MAX_SECRET_ENC_BYTES);
                            } else {
                                effSecretEnc = existing.getBuffer("webhook_secret_enc");
                            }

                            return validateTargetScopeAndRefs(conn, scope, effRuleType, effDeptId, effProjectCode, effVirtualKeyId, effProviderId)
                                    .compose(refs -> sql(conn, """
                                            UPDATE gw_alert_rule
                                            SET name=?, rule_type=?, severity=?, enabled=?, dept_id=?, project_code=?,
                                                virtual_key_id=?, provider_id=?, threshold_percent=?, min_sample_count=?,
                                                cooldown_sec=?, webhook_url_enc=?, webhook_url_masked=?, webhook_secret_enc=?,
                                                webhook_key_version=?, updated_at=UTC_TIMESTAMP(3)
                                            WHERE id=?
                                            """, effName, effRuleType, effSeverity, effEnabled ? 1 : 0, refs.deptId(),
                                            refs.projectCode() == null ? "" : refs.projectCode(),
                                            refs.virtualKeyId(), refs.providerId(), effThreshold, effMinSample, effCooldown,
                                            effUrlEnc, effUrlMasked, effSecretEnc, effKeyVer, ruleId))
                                    .compose(updated -> requireRow(conn, "SELECT * FROM gw_alert_rule WHERE id=?", ruleId))
                                    .map(GwAlertService::ruleView);
                        }))));
    }

    Future<Void> deleteRule(RoutingContext ctx) {
        long ruleId = id(ctx.pathParam("ruleId"), "ruleId");
        Actor actor = actor(ctx);
        return pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> requireRow(conn, "SELECT id, dept_id FROM gw_alert_rule WHERE id=? FOR UPDATE", ruleId)
                        .compose(row -> {
                            requireRuleManageAccess(scope, row.getLong("dept_id"));
                            return deleted(sql(conn, "DELETE FROM gw_alert_rule WHERE id=?", ruleId));
                        })));
    }

    Future<JsonObject> testWebhook(RoutingContext ctx) {
        long ruleId = id(ctx.pathParam("ruleId"), "ruleId");
        Actor actor = actor(ctx);
        return GwScope.keys(pool, actor)
                .compose(scope -> requireRow(pool, "SELECT * FROM gw_alert_rule WHERE id=?", ruleId)
                        .map(row -> {
                            requireRuleManageAccess(scope, row.getLong("dept_id"));
                            Buffer urlEnc = row.getBuffer("webhook_url_enc");
                            if (urlEnc == null || urlEnc.length() == 0) {
                                throw ApiException.invalid("webhookUrl", "Alert rule does not have a webhook configured");
                            }
                            String url = GwWebhookSender.decryptPacked(crypto, urlEnc);
                            String secret = GwWebhookSender.decryptPacked(crypto, row.getBuffer("webhook_secret_enc"));
                            JsonObject payload = new JsonObject()
                                    .put("event", "gw.alert.test")
                                    .put("timestamp", Instant.now().toString())
                                    .put("rule", new JsonObject()
                                            .put("id", Long.toString(row.getLong("id")))
                                            .put("name", row.getString("name"))
                                            .put("ruleType", row.getString("rule_type"))
                                            .put("severity", row.getString("severity")))
                                    .put("test", true);
                            return new TestWebhookRequest(url, secret, payload);
                        }))
                .compose(req -> webhookSender.send(req.url(), req.secret(), "gw.alert.test", req.payload()))
                .map(GwWebhookSender.DeliveryResult::toTestResultJson);
    }

    Future<JsonObject> listEvents(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        long pageNum = ((Number) params.getOrDefault("page", 1)).longValue();
        int pageSize = ((Number) params.getOrDefault("size", 20)).intValue();
        PageQuery page = new PageQuery(pageNum, pageSize, null, null, params);
        String status = (String) params.get("status");
        String severity = (String) params.get("severity");
        String ruleType = (String) params.get("ruleType");
        String deptFilter = (String) params.get("deptId");

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            var filter = new Filter();
            if (scope.kind() != DataScope.ALL) {
                scope.filterDepartments(filter, "dept_id");
            }
            if (status != null) filter.where("status=?", status);
            if (severity != null) filter.where("severity=?", severity);
            if (ruleType != null) filter.where("rule_type=?", ruleType);
            if (deptFilter != null) filter.where("dept_id=?", id(deptFilter, "deptId"));
            return filter.page(pool, page, "gw_alert_event", "triggered_at DESC, id DESC",
                    row -> Future.succeededFuture(eventView(row)));
        });
    }

    Future<JsonObject> updateEventStatus(RoutingContext ctx) {
        long eventId = id(ctx.pathParam("eventId"), "eventId");
        JsonObject body = body(ctx);
        String targetStatus = body.getString("status");
        if (!"ACKNOWLEDGED".equals(targetStatus) && !"RESOLVED".equals(targetStatus)) {
            throw ApiException.invalid("status", "status must be ACKNOWLEDGED or RESOLVED");
        }
        String resolutionNote = body.getString("resolutionNote");
        if (resolutionNote != null && resolutionNote.length() > 500) {
            throw ApiException.invalid("resolutionNote", "resolutionNote must not exceed 500 characters");
        }
        Actor actor = actor(ctx);

        return pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> requireRow(conn, "SELECT * FROM gw_alert_event WHERE id=? FOR UPDATE", eventId)
                        .compose(row -> {
                            Long deptId = row.getLong("dept_id");
                            if (deptId == null) {
                                if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                            } else {
                                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(deptId)) {
                                    throw ApiException.forbidden();
                                }
                            }
                            String current = row.getString("status");
                            boolean allowed = ("OPEN".equals(current) && ("ACKNOWLEDGED".equals(targetStatus) || "RESOLVED".equals(targetStatus)))
                                    || ("ACKNOWLEDGED".equals(current) && "RESOLVED".equals(targetStatus));
                            if (!allowed) {
                                throw ApiException.conflict("Cannot transition alert event from " + current + " to " + targetStatus);
                            }
                            Future<?> update;
                            if ("ACKNOWLEDGED".equals(targetStatus)) {
                                update = sql(conn, """
                                        UPDATE gw_alert_event
                                        SET status='ACKNOWLEDGED', acknowledged_by=?, acknowledged_at=UTC_TIMESTAMP(3),
                                            resolution_note=COALESCE(?, resolution_note)
                                        WHERE id=? AND status='OPEN'
                                        """, scope.userId(), resolutionNote, eventId);
                            } else {
                                update = sql(conn, """
                                        UPDATE gw_alert_event
                                        SET status='RESOLVED', resolved_by=?, resolved_at=UTC_TIMESTAMP(3),
                                            resolution_note=?
                                        WHERE id=? AND status IN ('OPEN', 'ACKNOWLEDGED')
                                        """, scope.userId(), resolutionNote, eventId);
                            }
                            return update.compose(res -> requireRow(conn, "SELECT * FROM gw_alert_event WHERE id=?", eventId))
                                    .map(GwAlertService::eventView);
                        })));
    }

    Future<JsonObject> evaluateManual(RoutingContext ctx) {
        return GwScope.keys(pool, actor(ctx))
                .compose(scope -> evaluateInternal(scope, true));
    }

    Future<Void> onReconcileAnomaly(JsonObject runView) {
        if (stopped || runView == null) return Future.succeededFuture();
        String status = runView.getString("status");
        if (!"MISMATCH".equals(status) && !"ERROR".equals(status)) {
            return Future.succeededFuture();
        }
        return pool.preparedQuery("""
                SELECT * FROM gw_alert_rule
                WHERE enabled = 1 AND rule_type = 'RECONCILE_MISMATCH'
                ORDER BY id ASC
                """).execute().compose(rows -> {
            List<GwAlertEvaluator.RuleSpec> rules = new ArrayList<>();
            for (Row row : rows) rules.add(toRuleSpec(row));
            if (rules.isEmpty()) return Future.succeededFuture();
            GwAlertEvaluator.AlertCandidate candidate = evaluator.buildReconcileAnomalyCandidate(runView);
            EvalAccumulator acc = new EvalAccumulator();
            Future<Void> chain = Future.succeededFuture();
            for (GwAlertEvaluator.RuleSpec rule : rules) {
                chain = chain.compose(ignored -> processCandidate(rule, candidate, acc));
            }
            return chain.map(ignored -> {
                dispatchPendingWebhooks(acc.pendingWebhooks);
                return (Void) null;
            });
        });
    }

    private Future<JsonObject> evaluateInternal(GwScope scope, boolean manual) {
        if (stopped) {
            return Future.succeededFuture(new JsonObject()
                    .put("evaluatedRules", 0).put("triggeredEvents", 0).put("suppressedEvents", 0));
        }
        return withEvalLock(manual, () -> loadEnabledRules(scope).compose(rules -> {
            EvalAccumulator acc = new EvalAccumulator();
            Future<Void> chain = Future.succeededFuture();
            for (GwAlertEvaluator.RuleSpec rule : rules) {
                acc.evaluatedRules++;
                if ("RECONCILE_MISMATCH".equals(rule.ruleType())) {
                    continue;
                }
                chain = chain.compose(ignored -> evaluator.evaluateRule(rule).compose(candidates -> {
                    Future<Void> candidateChain = Future.succeededFuture();
                    for (GwAlertEvaluator.AlertCandidate candidate : candidates) {
                        candidateChain = candidateChain.compose(v -> processCandidate(rule, candidate, acc));
                    }
                    return candidateChain;
                }));
            }
            return chain.map(ignored -> {
                dispatchPendingWebhooks(acc.pendingWebhooks);
                return new JsonObject()
                        .put("evaluatedRules", acc.evaluatedRules)
                        .put("triggeredEvents", acc.triggeredEvents)
                        .put("suppressedEvents", acc.suppressedEvents);
            });
        }));
    }

    private Future<List<GwAlertEvaluator.RuleSpec>> loadEnabledRules(GwScope scope) {
        var filter = new Filter().where("enabled = 1");
        if (scope != null && scope.kind() != DataScope.ALL) {
            scope.filterDepartments(filter, "dept_id");
        }
        return sql(pool, "SELECT * FROM gw_alert_rule" + filter.whereClause() + " ORDER BY id ASC",
                filter.params().toArray()).map(rows -> {
            List<GwAlertEvaluator.RuleSpec> specs = new ArrayList<>();
            for (Row row : rows) specs.add(toRuleSpec(row));
            return specs;
        });
    }

    private Future<Void> processCandidate(GwAlertEvaluator.RuleSpec rule, GwAlertEvaluator.AlertCandidate candidate,
                                          EvalAccumulator acc) {
        return checkCooldown(rule.id(), candidate.dedupKey(), rule.cooldownSec()).compose(allowed -> {
            if (!allowed) {
                acc.suppressedEvents++;
                return Future.succeededFuture();
            }
            String webhookStatus = rule.hasWebhook() ? "PENDING" : "NONE";
            return pool.preparedQuery("""
                    INSERT INTO gw_alert_event
                      (rule_id, rule_type, severity, status, dept_id, target_ref, dedup_key, title, detail_json,
                       webhook_status, triggered_at)
                    VALUES (?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3))
                    """).execute(Tuple.from(new Object[]{
                    rule.id(), rule.ruleType(), rule.severity(), candidate.deptId(),
                    GwWebhookSender.truncate(candidate.targetRef(), 128),
                    GwWebhookSender.truncate(candidate.dedupKey(), 191),
                    GwWebhookSender.truncate(candidate.title(), 200),
                    candidate.detail(), webhookStatus
            })).compose(insert -> {
                long eventId = insert.property(MySQLClient.LAST_INSERTED_ID);
                return requireRow(pool, "SELECT * FROM gw_alert_event WHERE id=?", eventId).map(row -> {
                    JsonObject view = eventView(row);
                    acc.triggeredEvents++;
                    vertx.eventBus().publish(GwTrafficStream.ALERT_TRIGGERED_ADDRESS, view);
                    if (rule.hasWebhook()) {
                        acc.pendingWebhooks.add(new PendingWebhook(eventId, rule, view));
                    }
                    return (Void) null;
                });
            });
        });
    }

    private Future<Boolean> checkCooldown(long ruleId, String dedupKey, int cooldownSec) {
        if (cooldownSec <= 0) return Future.succeededFuture(true);
        String normalizedDedup = GwWebhookSender.truncate(dedupKey, 191);
        return first(pool, """
                SELECT 1 FROM gw_alert_event
                WHERE rule_id=? AND dedup_key=? AND triggered_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL ? SECOND)
                LIMIT 1
                """, ruleId, normalizedDedup, cooldownSec).compose(existing -> {
            if (existing != null) return Future.succeededFuture(false);
            String cdKey = scripts.key("gw:alert:cd:" + ruleId + ":" + VirtualKeyCodec.sha256(normalizedDedup));
            return redis.send(Request.cmd(Command.SET).arg(cdKey).arg("1").arg("NX").arg("EX").arg(Integer.toString(cooldownSec)))
                    .map(reply -> reply != null);
        });
    }

    private void dispatchPendingWebhooks(List<PendingWebhook> pending) {
        if (pending.isEmpty() || stopped) return;
        for (PendingWebhook item : pending) {
            JsonObject payload = new JsonObject()
                    .put("event", "gw.alert.triggered")
                    .put("timestamp", item.eventView().getString("triggeredAt"))
                    .put("rule", new JsonObject()
                            .put("id", Long.toString(item.rule().id()))
                            .put("name", item.rule().name())
                            .put("ruleType", item.rule().ruleType())
                            .put("severity", item.rule().severity()))
                    .put("alert", item.eventView());

            webhookSender.send(item.rule().webhookUrl(), item.rule().webhookSecret(), "gw.alert.triggered", payload)
                    .compose(result -> updateWebhookOutcome(item.eventId(), result))
                    .onFailure(failure -> LOG.warn("Failed to record webhook outcome for event {}", item.eventId(), failure));
        }
    }

    private Future<Void> updateWebhookOutcome(long eventId, GwWebhookSender.DeliveryResult result) {
        if (result.delivered()) {
            return sql(pool, """
                    UPDATE gw_alert_event
                    SET webhook_status='DELIVERED', webhook_http_status=?, webhook_last_error=NULL,
                        webhook_delivered_at=UTC_TIMESTAMP(3)
                    WHERE id=?
                    """, result.httpStatus(), eventId).mapEmpty();
        }
        return sql(pool, """
                UPDATE gw_alert_event
                SET webhook_status='FAILED', webhook_http_status=?, webhook_last_error=?
                WHERE id=?
                """, result.httpStatus(), GwWebhookSender.truncate(result.errorMessage(), MAX_ERROR_LEN), eventId).mapEmpty();
    }

    private Future<JsonObject> withEvalLock(boolean manual, Supplier<Future<JsonObject>> action) {
        String lockKey = "gw:lock:alert:eval";
        String token = UUID.randomUUID().toString();
        return redis.send(Request.cmd(Command.SET).arg(scripts.key(lockKey)).arg(token).arg("NX").arg("PX").arg(LOCK_TTL_MS))
                .compose(acquired -> {
                    if (acquired == null) {
                        if (manual) {
                            return Future.failedFuture(ApiException.conflict("Alert evaluation is already in progress"));
                        }
                        return Future.succeededFuture(new JsonObject()
                                .put("evaluatedRules", 0).put("triggeredEvents", 0).put("suppressedEvents", 0));
                    }
                    Future<JsonObject> run;
                    try {
                        run = action.get();
                    } catch (Throwable syncFailure) {
                        run = Future.failedFuture(syncFailure);
                    }
                    return run.transform(outcome -> releaseLock(lockKey, token).transform(ignored ->
                            outcome.succeeded()
                                    ? Future.succeededFuture(outcome.result())
                                    : Future.failedFuture(outcome.cause())));
                });
    }

    private Future<Void> releaseLock(String lockKey, String token) {
        return scripts.eval(GwScripts.UNLOCK, List.of(lockKey), token)
                .<Void>mapEmpty()
                .recover(ignored -> Future.succeededFuture());
    }

    private GwAlertEvaluator.RuleSpec toRuleSpec(Row row) {
        String url = GwWebhookSender.decryptPacked(crypto, row.getBuffer("webhook_url_enc"));
        String secret = GwWebhookSender.decryptPacked(crypto, row.getBuffer("webhook_secret_enc"));
        String projectCode = row.getString("project_code");
        return new GwAlertEvaluator.RuleSpec(
                row.getLong("id"),
                row.getString("name"),
                row.getString("rule_type"),
                row.getString("severity"),
                row.getLong("dept_id"),
                projectCode == null || projectCode.isEmpty() ? null : projectCode,
                row.getLong("virtual_key_id"),
                row.getLong("provider_id"),
                nullableInt(row, "threshold_percent"),
                nullableInt(row, "min_sample_count"),
                nullableInt(row, "cooldown_sec"),
                url,
                secret);
    }

    private Future<TargetRefs> validateTargetScopeAndRefs(SqlClient conn, GwScope scope, String ruleType,
                                                          Long deptId, String projectCode, Long virtualKeyId, Long providerId) {
        return switch (ruleType) {
            case "PROVIDER_HEALTH" -> {
                if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                if (deptId != null || projectCode != null || virtualKeyId != null) {
                    throw ApiException.invalid("ruleType",
                            "PROVIDER_HEALTH rules must not specify deptId, projectCode, or virtualKeyId");
                }
                if (providerId == null) yield Future.succeededFuture(new TargetRefs(null, null, null, null));
                yield requireRow(conn, "SELECT id FROM gw_provider WHERE id=? FOR SHARE", providerId)
                        .map(ignored -> new TargetRefs(null, null, null, providerId));
            }
            case "RECONCILE_MISMATCH" -> {
                if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                if (deptId != null || projectCode != null || virtualKeyId != null || providerId != null) {
                    throw ApiException.invalid("ruleType",
                            "RECONCILE_MISMATCH rules must not specify target scopes");
                }
                yield Future.succeededFuture(new TargetRefs(null, null, null, null));
            }
            case "DEPT_BUDGET_RATIO" -> {
                if (projectCode != null || virtualKeyId != null || providerId != null) {
                    throw ApiException.invalid("ruleType",
                            "DEPT_BUDGET_RATIO rules only support deptId target");
                }
                if (deptId == null) {
                    if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                    yield Future.succeededFuture(new TargetRefs(null, null, null, null));
                }
                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(deptId)) throw ApiException.forbidden();
                yield requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", deptId)
                        .map(ignored -> new TargetRefs(deptId, null, null, null));
            }
            case "PROJECT_BUDGET_RATIO" -> {
                if (virtualKeyId != null || providerId != null) {
                    throw ApiException.invalid("ruleType",
                            "PROJECT_BUDGET_RATIO rules must not specify virtualKeyId or providerId");
                }
                if (projectCode != null) {
                    yield requireRow(conn, "SELECT dept_id FROM gw_project WHERE project_code=? FOR SHARE", projectCode)
                            .map(row -> {
                                long projectDeptId = row.getLong("dept_id");
                                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(projectDeptId)) {
                                    throw ApiException.forbidden();
                                }
                                if (deptId != null && !deptId.equals(projectDeptId)) {
                                    throw ApiException.invalid("deptId", "Project does not belong to specified deptId");
                                }
                                return new TargetRefs(projectDeptId, projectCode, null, null);
                            });
                }
                if (deptId == null) {
                    if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                    yield Future.succeededFuture(new TargetRefs(null, null, null, null));
                }
                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(deptId)) throw ApiException.forbidden();
                yield requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", deptId)
                        .map(ignored -> new TargetRefs(deptId, null, null, null));
            }
            case "KEY_QUOTA_RATIO" -> {
                if (projectCode != null || providerId != null) {
                    throw ApiException.invalid("ruleType",
                            "KEY_QUOTA_RATIO rules must not specify projectCode or providerId");
                }
                if (virtualKeyId != null) {
                    yield requireRow(conn, "SELECT dept_id FROM gw_virtual_key WHERE id=? FOR SHARE", virtualKeyId)
                            .map(row -> {
                                long keyDeptId = row.getLong("dept_id");
                                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(keyDeptId)) {
                                    throw ApiException.forbidden();
                                }
                                if (deptId != null && !deptId.equals(keyDeptId)) {
                                    throw ApiException.invalid("deptId", "Virtual key does not belong to specified deptId");
                                }
                                return new TargetRefs(keyDeptId, null, virtualKeyId, null);
                            });
                }
                if (deptId == null) {
                    if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
                    yield Future.succeededFuture(new TargetRefs(null, null, null, null));
                }
                if (scope.kind() == DataScope.SELF || !scope.seesDepartment(deptId)) throw ApiException.forbidden();
                yield requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", deptId)
                        .map(ignored -> new TargetRefs(deptId, null, null, null));
            }
            default -> Future.failedFuture(ApiException.invalid("ruleType", "Unsupported ruleType"));
        };
    }

    private static void requireRuleManageAccess(GwScope scope, Long deptId) {
        if (deptId == null) {
            if (scope.kind() != DataScope.ALL) throw ApiException.forbidden();
        } else {
            if (scope.kind() == DataScope.SELF || !scope.seesDepartment(deptId)) throw ApiException.forbidden();
        }
    }

    private static String trimNonBlank(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            throw ApiException.invalid(field, field + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw ApiException.invalid(field, field + " exceeds max length " + maxLen);
        }
        return trimmed;
    }

    private static String requireRuleType(String ruleType) {
        if (ruleType == null || !RULE_TYPES.contains(ruleType)) {
            throw ApiException.invalid("ruleType", "Unsupported ruleType");
        }
        return ruleType;
    }

    private static String requireSeverity(String severity) {
        if (severity == null || !SEVERITIES.contains(severity)) {
            throw ApiException.invalid("severity", "Unsupported severity");
        }
        return severity;
    }

    private static Long nullableId(String raw, String field) {
        return raw == null ? null : id(raw, field);
    }

    private static String normalizeProjectCode(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Integer normalizeThreshold(String ruleType, Integer value, boolean requiredForRatio) {
        if ("RECONCILE_MISMATCH".equals(ruleType)) {
            return null;
        }
        if (value == null) {
            if (requiredForRatio) {
                throw ApiException.invalid("thresholdPercent", "thresholdPercent is required for " + ruleType);
            }
            return null;
        }
        if (value < 1 || value > 100) {
            throw ApiException.invalid("thresholdPercent", "thresholdPercent must be between 1 and 100");
        }
        return value;
    }

    private static JsonObject ruleView(Row row) {
        Long deptId = row.getLong("dept_id");
        String projectCode = row.getString("project_code");
        Long virtualKeyId = row.getLong("virtual_key_id");
        Long providerId = row.getLong("provider_id");
        Long createdBy = row.getLong("created_by");
        Buffer secretEnc = row.getBuffer("webhook_secret_enc");
        return timestamps(row, new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("name", row.getString("name"))
                .put("ruleType", row.getString("rule_type"))
                .put("severity", row.getString("severity"))
                .put("enabled", boolVal(row, "enabled"))
                .put("deptId", deptId == null ? null : Long.toString(deptId))
                .put("projectCode", projectCode == null || projectCode.isEmpty() ? null : projectCode)
                .put("virtualKeyId", virtualKeyId == null ? null : Long.toString(virtualKeyId))
                .put("providerId", providerId == null ? null : Long.toString(providerId))
                .put("thresholdPercent", nullableInt(row, "threshold_percent"))
                .put("minSampleCount", nullableInt(row, "min_sample_count"))
                .put("cooldownSec", nullableInt(row, "cooldown_sec"))
                .put("webhookUrlMasked", row.getString("webhook_url_masked"))
                .put("hasWebhookSecret", secretEnc != null && secretEnc.length() > 0)
                .put("createdBy", createdBy == null ? null : Long.toString(createdBy)));
    }

    private static JsonObject eventView(Row row) {
        Long deptId = row.getLong("dept_id");
        Long acknowledgedBy = row.getLong("acknowledged_by");
        Long resolvedBy = row.getLong("resolved_by");
        JsonObject detail = row.getJsonObject("detail_json");
        return new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("ruleId", Long.toString(row.getLong("rule_id")))
                .put("ruleType", row.getString("rule_type"))
                .put("severity", row.getString("severity"))
                .put("status", row.getString("status"))
                .put("deptId", deptId == null ? null : Long.toString(deptId))
                .put("targetRef", row.getString("target_ref"))
                .put("dedupKey", row.getString("dedup_key"))
                .put("title", row.getString("title"))
                .put("detail", detail == null ? new JsonObject() : detail)
                .put("webhookStatus", row.getString("webhook_status"))
                .put("webhookHttpStatus", nullableInt(row, "webhook_http_status"))
                .put("webhookLastError", row.getString("webhook_last_error"))
                .put("webhookDeliveredAt", timestamp(row, "webhook_delivered_at"))
                .put("acknowledgedBy", acknowledgedBy == null ? null : Long.toString(acknowledgedBy))
                .put("acknowledgedAt", timestamp(row, "acknowledged_at"))
                .put("resolvedBy", resolvedBy == null ? null : Long.toString(resolvedBy))
                .put("resolvedAt", timestamp(row, "resolved_at"))
                .put("resolutionNote", row.getString("resolution_note"))
                .put("triggeredAt", timestamp(row, "triggered_at"));
    }

    private static Integer nullableInt(Row row, String column) {
        Object val = row.getValue(column);
        return val instanceof Number n ? n.intValue() : null;
    }

    private static boolean boolVal(Row row, String column) {
        Object val = row.getValue(column);
        if (val instanceof Boolean b) return b;
        return val instanceof Number n && n.intValue() != 0;
    }

    private record TargetRefs(Long deptId, String projectCode, Long virtualKeyId, Long providerId) {}

    private record TestWebhookRequest(String url, String secret, JsonObject payload) {}

    private record PendingWebhook(long eventId, GwAlertEvaluator.RuleSpec rule, JsonObject eventView) {}

    private static final class EvalAccumulator {
        int evaluatedRules;
        int triggeredEvents;
        int suppressedEvents;
        final List<PendingWebhook> pendingWebhooks = new ArrayList<>();
    }
}
