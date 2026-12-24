package io.adminplatform.security;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Client;
import io.adminplatform.api.IdentityDirectory.Credentials;
import io.adminplatform.runtime.Utc;
import io.adminplatform.infra.RedisScript;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Response;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class Sessions {
    private static final String INDEX = "sessions:index";
    private static final RedisScript CREATE = RedisScript.of("sessions-create", """
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ARGV[4])
            redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', ARGV[4])
            if ARGV[6] == 'true' then
                for _, sid in ipairs(redis.call('ZRANGE', KEYS[3], 0, -1)) do
                    redis.call('DEL', ARGV[5] .. sid)
                    redis.call('ZREM', KEYS[2], sid)
                end
                redis.call('DEL', KEYS[3])
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PXAT', ARGV[2])
            redis.call('ZADD', KEYS[2], ARGV[2], ARGV[3])
            redis.call('ZADD', KEYS[3], ARGV[2], ARGV[3])
            local last = redis.call('ZREVRANGE', KEYS[3], 0, 0, 'WITHSCORES')
            redis.call('PEXPIREAT', KEYS[3], last[2])
            return 1
            """);
    private static final RedisScript READ = RedisScript.of("sessions-read", """
            local raw=redis.call('GET', KEYS[1])
            if not raw then return nil end
            local session=cjson.decode(raw)
            if ARGV[1] ~= '' and tonumber(ARGV[1]) > session.seen + 1000 then
                session.seen=tonumber(ARGV[1])
                raw=cjson.encode(session)
                redis.call('SET', KEYS[1], raw, 'KEEPTTL')
            end
            return raw
            """);
    private static final RedisScript ROTATE = RedisScript.of("sessions-rotate", """
            local raw=redis.call('GET', KEYS[1])
            if not raw then return nil end
            local session=cjson.decode(raw)
            if session.refresh ~= ARGV[1] then return nil end
            session.refresh=ARGV[2]
            session.seen=tonumber(ARGV[3])
            raw=cjson.encode(session)
            redis.call('SET', KEYS[1], raw, 'KEEPTTL')
            return raw
            """);
    private static final RedisScript REVOKE = RedisScript.of("sessions-revoke", """
            local raw=redis.call('GET', KEYS[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            if not raw then return 0 end
            local session=cjson.decode(raw)
            redis.call('DEL', KEYS[1])
            redis.call('ZREM', ARGV[2] .. session.userId, ARGV[1])
            return 1
            """);
    private static final RedisScript REVOKE_USER = RedisScript.of("sessions-revoke-user", """
            for _, sid in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
                redis.call('DEL', ARGV[1] .. sid)
                redis.call('ZREM', KEYS[2], sid)
            end
            redis.call('DEL', KEYS[1])
            return 1
            """);
    private static final RedisScript LIST_BATCH = RedisScript.of("sessions-list-batch", """
            local ids=redis.call('ZRANGE', KEYS[1], ARGV[1], ARGV[2])
            local data={}
            for _, sid in ipairs(ids) do
                local raw=redis.call('GET', ARGV[3] .. sid)
                if raw then table.insert(data, raw) end
            end
            return {#ids, data}
            """);
    private final RedisStore redis;
    private final boolean single;

    public Sessions(RedisStore redis, boolean single) {
        this.redis = redis;
        this.single = single;
    }

    public record Session(String sessionId, String userId, String username, String version, String ip, String userAgent,
                          long created, long seen, long expires) {
        public JsonObject view(String current) {
            return new JsonObject().put("sessionId", sessionId).put("userId", userId).put("username", username)
                    .put("ip", ip).put("userAgent", userAgent).put("createdAt", Utc.format(Instant.ofEpochMilli(created)))
                    .put("lastSeenAt", Utc.format(Instant.ofEpochMilli(seen))).put("expiresAt", Utc.format(Instant.ofEpochMilli(expires)))
                    .put("current", sessionId.equals(current));
        }
    }

    Future<Session> create(String sid, Credentials account, Client client, String refresh, int ttlSeconds) {
        long now = System.currentTimeMillis();
        long expires = now + ttlSeconds * 1000L;
        var json = new JsonObject().put("sessionId", sid).put("userId", account.id()).put("username", account.username())
                .put("version", account.authVersion()).put("ip", client.ip()).put("userAgent", client.userAgent())
                .put("created", now).put("seen", now).put("expires", expires).put("refresh", Secrets.digest(refresh));
        return redis.eval(CREATE, List.of("session:" + sid, INDEX, "sessions:user:" + account.id()), json.encode(),
                Long.toString(expires), sid, Long.toString(now), redis.key("session:"), Boolean.toString(single))
                .map(ignored -> decode(json));
    }

    public Future<Session> read(String sid, boolean touch) {
        return redis.eval(READ, List.of("session:" + sid), touch ? Long.toString(System.currentTimeMillis()) : "")
                .map(Sessions::decode);
    }

    Future<Session> rotate(String sid, String previous, String next) {
        return redis.eval(ROTATE, List.of("session:" + sid), Secrets.digest(previous), Secrets.digest(next),
                Long.toString(System.currentTimeMillis())).map(Sessions::decode);
    }

    public Future<Boolean> revoke(String sid) {
        return redis.eval(REVOKE, List.of("session:" + sid, INDEX), sid, redis.key("sessions:user:"))
                .map(response -> response.toInteger() == 1);
    }

    public Future<Void> revokeUser(String user) {
        return redis.eval(REVOKE_USER, List.of("sessions:user:" + user, INDEX), redis.key("session:")).mapEmpty();
    }

    public Future<List<Session>> list(String userId) {
        String index = userId == null ? INDEX : "sessions:user:" + userId;
        return redis.send(Command.ZREMRANGEBYSCORE, redis.key(index), "-inf", Long.toString(System.currentTimeMillis()))
                .compose(ignored -> collect(index, 0, new java.util.LinkedHashMap<>()));
    }

    private Future<List<Session>> collect(String index, long start, java.util.Map<String, Session> sessions) {
        return redis.eval(LIST_BATCH, List.of(index), Long.toString(start), Long.toString(start + 127), redis.key("session:"))
                .compose(batch -> {
                    for (Response raw : batch.get(1)) {
                        Session session = decode(raw);
                        sessions.put(session.sessionId(), session);
                    }
                    if (batch.get(0).toInteger() < 128) return Future.succeededFuture(List.copyOf(sessions.values()));
                    return collect(index, start + 128, sessions);
                });
    }

    private static Session decode(Response value) {
        return value == null ? null : decode(new JsonObject(value.toString()));
    }

    private static Session decode(JsonObject value) {
        return new Session(value.getString("sessionId"), value.getString("userId"), value.getString("username"),
                value.getString("version"), value.getString("ip"), value.getString("userAgent"),
                value.getLong("created"), value.getLong("seen"), value.getLong("expires"));
    }
}
