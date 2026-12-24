package io.adminplatform.extension.gateway;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Provider;

/**
 * Shared formatting, EventBus broadcast, and upstream header helpers for gw_media_job.
 */
final class GwMediaJobSupport {
    private static final DateTimeFormatter UTC_TS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private GwMediaJobSupport() {}

    static JsonObject toView(Row row, boolean includeCost) {
        String status = row.getString("status");
        boolean terminal = "SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELED".equals(status);
        String storageMode = row.getString("content_storage_mode");
        String contentPath = row.getString("content_path");
        String upstreamUrl = row.getString("upstream_content_url");
        LocalDateTime expires = row.getLocalDateTime("content_expires_at");
        Instant expiresAt = expires == null ? null : expires.toInstant(ZoneOffset.UTC);
        boolean notExpired = expiresAt == null || expiresAt.isAfter(Instant.now());
        boolean contentAvailable = "SUCCEEDED".equals(status) && notExpired
                && ("LOCAL_CACHE".equals(storageMode) ? contentPath != null && !contentPath.isBlank()
                : (upstreamUrl != null && !upstreamUrl.isBlank()) || row.getString("upstream_task_id") != null);

        Long holdId = row.getLong("ledger_hold_id");
        Long billed = row.getLong("billed_nano_usd");
        Long estimated = row.getLong("estimated_cost_nano_usd");
        Long upstreamCost = row.getLong("upstream_cost_nano_usd");

        JsonObject json = new JsonObject()
                .put("jobId", row.getString("job_id"))
                .put("routeType", row.getString("route_type"))
                .put("status", status)
                .put("progressPct", row.getInteger("progress_pct"))
                .put("modelCode", row.getString("model_code"))
                .put("inboundProtocol", row.getString("inbound_protocol"))
                .put("upstreamProtocol", row.getString("upstream_protocol"))
                .put("virtualKeyId", Long.toString(row.getLong("virtual_key_id")))
                .put("deptId", Long.toString(row.getLong("dept_id")))
                .put("projectCode", row.getString("project_code") == null ? "" : row.getString("project_code"))
                .put("failureCategory", row.getString("failure_category"))
                .put("estimatedCostNanoUsd", Long.toString(estimated == null ? 0L : estimated))
                .put("billedNanoUsd", terminal ? Long.toString(billed == null ? 0L : billed) : null)
                .put("ledgerHoldId", holdId == null ? null : Long.toString(holdId))
                .put("contentAvailable", contentAvailable)
                .put("contentExpiresAt", expiresAt == null ? null : UTC_TS.format(expiresAt))
                .put("createdAt", formatTs(row.getLocalDateTime("created_at")))
                .put("updatedAt", formatTs(row.getLocalDateTime("updated_at")))
                .put("finishedAt", formatTs(row.getLocalDateTime("completed_at")));
        if (includeCost) {
            json.put("upstreamCostNanoUsd", terminal ? Long.toString(upstreamCost == null ? 0L : upstreamCost) : null);
        }
        return json;
    }

    static void publishEvent(Vertx vertx, Row row) {
        if (vertx == null || row == null) return;
        JsonObject payload = new JsonObject()
                .put("ownerUserId", row.getLong("owner_user_id"))
                .put("deptId", row.getLong("dept_id"))
                .put("job", toView(row, true));
        vertx.eventBus().publish(GwTrafficStream.MEDIA_JOB_ADDRESS, payload);
    }

    static MultiMap upstreamAuthHeaders(Provider provider) {
        MultiMap headers = HttpHeaders.headers();
        GwSessionHeaders.resolve(provider.headers(), null).forEach(headers::set);
        if (provider.protocol() == Protocol.GEMINI) {
            headers.set("x-goog-api-key", provider.apiKey());
        } else {
            headers.set("authorization", "Bearer " + provider.apiKey());
        }
        return headers;
    }

    private static String formatTs(LocalDateTime dt) {
        return dt == null ? null : UTC_TS.format(dt.toInstant(ZoneOffset.UTC));
    }
}
