package io.adminplatform.security;

import io.adminplatform.infra.RedisScript;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RedisStore {
    private static final int MAX_RAW_SCRIPT_CACHE = 256;
    private final Redis redis;
    private final String prefix;
    private final RedisScriptExecutor scripts;
    private final ConcurrentHashMap<String, RedisScript> rawScripts = new ConcurrentHashMap<>();

    public RedisStore(Redis redis, String prefix) {
        this.redis = redis;
        this.prefix = prefix == null ? "" : prefix;
        this.scripts = new RedisScriptExecutor(redis, this.prefix);
    }

    public String key(String key) { return prefix + key; }

    public RedisScriptExecutor scripts() { return scripts; }

    public Future<Response> send(Command command, String... arguments) {
        var request = Request.cmd(command);
        for (String arg : arguments) request.arg(arg);
        return redis.send(request).timeout(RedisScriptExecutor.DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    public Future<Response> eval(RedisScript script, List<String> keys, String... arguments) {
        return scripts.eval(script, keys, arguments);
    }

    public Future<Response> eval(String script, List<String> keys, String... arguments) {
        RedisScript compiled = rawScripts.get(script);
        if (compiled == null) {
            compiled = RedisScript.of("inline-" + Integer.toHexString(script.hashCode()), script);
            if (rawScripts.size() < MAX_RAW_SCRIPT_CACHE) {
                RedisScript existing = rawScripts.putIfAbsent(script, compiled);
                if (existing != null) compiled = existing;
            }
        }
        return scripts.eval(compiled, keys, arguments);
    }

    public Future<Void> ping() { return send(Command.PING).mapEmpty(); }
}
