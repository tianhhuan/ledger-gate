package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

final class GwRateLimitAndBudgetService {
    @FunctionalInterface
    interface SpendRehydrator {
        Future<Void> ensureForPreflight(long keyId, long deptId, YearMonth month);
    }

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final Redis redis;
    private final String prefix;
    private final String script;
    private final String mediaPreflightScript;
    private final String mediaReleaseScript;
    private final SpendRehydrator rehydrator;

    GwRateLimitAndBudgetService(Redis redis, String prefix) {
        this(redis, prefix, null);
    }

    GwRateLimitAndBudgetService(Redis redis, String prefix, SpendRehydrator rehydrator) {
        this.redis = redis;
        this.prefix = prefix;
        this.rehydrator = rehydrator;
        this.script = loadScript("/gw-preflight.lua");
        this.mediaPreflightScript = loadScript("/gw-media-preflight.lua");
        this.mediaReleaseScript = loadScript("/gw-media-release.lua");
    }

    static String loadScript(String path) {
        try (var source = GwRateLimitAndBudgetService.class.getResourceAsStream(path)) {
            if (source == null) throw new IllegalStateException("Missing gateway script: " + path);
            return new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not load gateway script: " + path, failure);
        }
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
        return redis.send(Request.cmd(Command.EVAL).arg(script).arg(6)
                .arg(prefix + "gw:rl:rpm:" + minute)
                .arg(prefix + "gw:rl:tpm:" + minute)
                .arg(prefix + "gw:spend:key:" + key.id() + ":" + month)
                .arg(prefix + "gw:spend:key:" + key.id() + ":total")
                .arg(prefix + "gw:spend:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:frozen:dept:" + key.deptId() + ":" + month)
                .arg(limit(key.rpm())).arg(limit(key.tpm())).arg(limit(key.monthlyQuota()))
                .arg(limit(key.totalQuota())).arg(deptLimit == null ? "-1" : deptLimit)
                .arg(allowRehydrate ? "1" : "0")).map(Object::toString);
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
        return redis.send(Request.cmd(Command.EVAL).arg(mediaPreflightScript).arg(7)
                .arg(prefix + "gw:rl:rpm:" + minute)
                .arg(prefix + "gw:rl:tpm:" + minute)
                .arg(prefix + "gw:spend:key:" + key.id() + ":" + month)
                .arg(prefix + "gw:spend:key:" + key.id() + ":total")
                .arg(prefix + "gw:spend:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:frozen:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:jobs:active:" + key.id())
                .arg(limit(key.rpm())).arg(limit(key.tpm())).arg(limit(key.monthlyQuota()))
                .arg(limit(key.totalQuota())).arg(deptLimit == null ? "-1" : deptLimit)
                .arg(allowRehydrate ? "1" : "0")
                .arg(limit(key.maxConcurrentJobs()))).map(Object::toString);
    }

    Future<Void> reserveMediaFrozen(long deptId, YearMonth month, long amount) {
        if (amount <= 0) return Future.succeededFuture();
        String cycle = month.format(DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT));
        return redis.send(Request.cmd(Command.EVAL).arg(mediaReleaseScript).arg(5)
                .arg(prefix + "gw:jobs:active:0")
                .arg(prefix + "gw:frozen:dept:" + deptId + ":" + cycle)
                .arg(prefix + "gw:spend:key:0:" + cycle)
                .arg(prefix + "gw:spend:key:0:total")
                .arg(prefix + "gw:spend:dept:" + deptId + ":" + cycle)
                .arg("0").arg(Long.toString(amount)).arg("0").arg("0")).mapEmpty();
    }

    Future<Void> settleOrReleaseMedia(long keyId, long deptId, YearMonth month,
                                      long releaseFrozenAmount, long billedNanoUsd) {
        String cycle = month.format(DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT));
        return redis.send(Request.cmd(Command.EVAL).arg(mediaReleaseScript).arg(5)
                .arg(prefix + "gw:jobs:active:" + keyId)
                .arg(prefix + "gw:frozen:dept:" + deptId + ":" + cycle)
                .arg(prefix + "gw:spend:key:" + keyId + ":" + cycle)
                .arg(prefix + "gw:spend:key:" + keyId + ":total")
                .arg(prefix + "gw:spend:dept:" + deptId + ":" + cycle)
                .arg("1")
                .arg("0")
                .arg(Long.toString(Math.max(0L, releaseFrozenAmount)))
                .arg(Long.toString(Math.max(0L, billedNanoUsd)))).mapEmpty();
    }

    private static String limit(Number value) { return value == null ? "-1" : value.toString(); }
}
