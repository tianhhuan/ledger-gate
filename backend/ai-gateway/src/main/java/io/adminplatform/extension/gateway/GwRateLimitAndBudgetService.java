package io.adminplatform.extension.gateway;

import io.adminplatform.infra.LuaScriptLoader;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.redis.client.Redis;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

final class GwRateLimitAndBudgetService {
    @FunctionalInterface
    interface SpendRehydrator {
        Future<Void> ensureForPreflight(long keyId, long deptId, YearMonth month);
    }

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final RedisScriptExecutor scripts;
    private final SpendRehydrator rehydrator;

    GwRateLimitAndBudgetService(Redis redis, String prefix) {
        this(new RedisScriptExecutor(redis, prefix), null);
    }

    GwRateLimitAndBudgetService(Redis redis, String prefix, SpendRehydrator rehydrator) {
        this(new RedisScriptExecutor(redis, prefix), rehydrator);
    }

    GwRateLimitAndBudgetService(RedisScriptExecutor scripts, SpendRehydrator rehydrator) {
        this.scripts = scripts;
        this.rehydrator = rehydrator;
    }

    static String loadScript(String path) {
        return LuaScriptLoader.load(GwRateLimitAndBudgetService.class, path);
    }

    Future<String> check(GwConfigSnapshot.Key key, String deptLimit, Instant now) {
        return evalCheck(key, deptLimit, now, rehydrator != null).compose(result -> {
            if (!"REHYDRATE".equals(result) || rehydrator == null) return Future.succeededFuture(result);
            YearMonth month = YearMonth.from(now.atZone(ZoneOffset.UTC));
            return rehydrator.ensureForPreflight(key.id(), key.deptId(), month)
                    .recover(ignored -> Future.succeededFuture())
                    .compose(ignored -> evalCheck(key, deptLimit, now, false));
        });
    }

    private Future<String> evalCheck(GwConfigSnapshot.Key key, String deptLimit, Instant now, boolean allowRehydrate) {
        String minute = key.id() + ":" + Math.floorDiv(now.getEpochSecond(), 60);
        String month = MONTH.format(now);
        return scripts.eval(GwScripts.PREFLIGHT, List.of(
                        "gw:rl:rpm:" + minute,
                        "gw:rl:tpm:" + minute,
                        "gw:spend:key:" + key.id() + ":" + month,
                        "gw:spend:key:" + key.id() + ":total",
                        "gw:spend:dept:" + key.deptId() + ":" + month,
                        "gw:frozen:dept:" + key.deptId() + ":" + month),
                limit(key.rpm()), limit(key.tpm()), limit(key.monthlyQuota()),
                limit(key.totalQuota()), deptLimit == null ? "-1" : deptLimit,
                allowRehydrate ? "1" : "0").map(Object::toString);
    }

    Future<String> checkMedia(GwConfigSnapshot.Key key, String deptLimit, Instant now) {
        return evalMediaCheck(key, deptLimit, now, rehydrator != null).compose(result -> {
            if (!"REHYDRATE".equals(result) || rehydrator == null) return Future.succeededFuture(result);
            YearMonth month = YearMonth.from(now.atZone(ZoneOffset.UTC));
            return rehydrator.ensureForPreflight(key.id(), key.deptId(), month)
                    .recover(ignored -> Future.succeededFuture())
                    .compose(ignored -> evalMediaCheck(key, deptLimit, now, false));
        });
    }

    private Future<String> evalMediaCheck(GwConfigSnapshot.Key key, String deptLimit, Instant now, boolean allowRehydrate) {
        String minute = key.id() + ":" + Math.floorDiv(now.getEpochSecond(), 60);
        String month = MONTH.format(now);
        return scripts.eval(GwScripts.MEDIA_PREFLIGHT, List.of(
                        "gw:rl:rpm:" + minute,
                        "gw:rl:tpm:" + minute,
                        "gw:spend:key:" + key.id() + ":" + month,
                        "gw:spend:key:" + key.id() + ":total",
                        "gw:spend:dept:" + key.deptId() + ":" + month,
                        "gw:frozen:dept:" + key.deptId() + ":" + month,
                        "gw:jobs:active:" + key.id()),
                limit(key.rpm()), limit(key.tpm()), limit(key.monthlyQuota()),
                limit(key.totalQuota()), deptLimit == null ? "-1" : deptLimit,
                allowRehydrate ? "1" : "0",
                limit(key.maxConcurrentJobs())).map(Object::toString);
    }

    Future<Void> reserveMediaFrozen(long deptId, YearMonth month, long amount) {
        if (amount <= 0) return Future.succeededFuture();
        String cycle = month.format(DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT));
        return scripts.eval(GwScripts.MEDIA_RELEASE, List.of(
                        "gw:jobs:active:0",
                        "gw:frozen:dept:" + deptId + ":" + cycle,
                        "gw:spend:key:0:" + cycle,
                        "gw:spend:key:0:total",
                        "gw:spend:dept:" + deptId + ":" + cycle),
                "0", Long.toString(amount), "0", "0").mapEmpty();
    }

    Future<Void> settleOrReleaseMedia(long keyId, long deptId, YearMonth month,
                                      long releaseFrozenAmount, long billedNanoUsd) {
        String cycle = month.format(DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT));
        return scripts.eval(GwScripts.MEDIA_RELEASE, List.of(
                        "gw:jobs:active:" + keyId,
                        "gw:frozen:dept:" + deptId + ":" + cycle,
                        "gw:spend:key:" + keyId + ":" + cycle,
                        "gw:spend:key:" + keyId + ":total",
                        "gw:spend:dept:" + deptId + ":" + cycle),
                "1",
                "0",
                Long.toString(Math.max(0L, releaseFrozenAmount)),
                Long.toString(Math.max(0L, billedNanoUsd))).mapEmpty();
    }

    private static String limit(Number value) { return value == null ? "-1" : value.toString(); }
}
