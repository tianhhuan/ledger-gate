package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;

import static io.adminplatform.extension.gateway.GwHttpSupport.first;

record GwKeyTemplates(Long monthly, Integer rpm, Integer tpm, Integer concurrentJobs) {
    static Future<GwKeyTemplates> effective(SqlClient db, Long dept, boolean lock) {
        if (dept == null) return Future.succeededFuture(new GwKeyTemplates(0L, 0, 0, 0));
        return first(db, """
                SELECT * FROM gw_dept_quota_policy WHERE dept_id IN (?,0) AND enabled=1
                ORDER BY dept_id DESC LIMIT 1
                """ + (lock ? " FOR SHARE" : ""), dept).map(row -> row == null ? new GwKeyTemplates(0L, 0, 0, 0) : from(row));
    }

    static GwKeyTemplates from(Row row) {
        return new GwKeyTemplates(row.getLong("self_key_max_monthly_quota_nano_usd"), row.getInteger("self_key_max_rpm"),
                row.getInteger("self_key_max_tpm"), row.getInteger("self_key_max_concurrent_jobs"));
    }

    JsonObject json() {
        return new JsonObject().put("selfKeyMaxMonthlyQuotaNanoUsd", monthly == null ? "0" : monthly.toString())
                .put("selfKeyMaxRpm", rpm == null ? 0 : rpm).put("selfKeyMaxTpm", tpm == null ? 0 : tpm)
                .put("selfKeyMaxConcurrentJobs", concurrentJobs == null ? 0 : concurrentJobs);
    }

    void check(Long monthlyLimit, Integer rpmLimit, Integer tpmLimit, Integer jobsLimit) {
        check("monthlyQuotaNanoUsd", monthly, monthlyLimit);
        check("rpmLimit", rpm, rpmLimit);
        check("tpmLimit", tpm, tpmLimit);
        check("maxConcurrentJobs", concurrentJobs, jobsLimit);
    }

    private static void check(String field, Number max, Number value) {
        if (max != null && (value == null || value.longValue() > max.longValue()))
            throw ApiException.unprocessable(field, "VALIDATION_FAILED", "A value at or below the self-service maximum is required");
    }
}
