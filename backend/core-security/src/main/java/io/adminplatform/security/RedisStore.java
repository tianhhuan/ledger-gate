package io.adminplatform.security;

import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class RedisStore {
    private final Redis redis;
    private final String prefix;

    public RedisStore(Redis redis, String prefix) {
        this.redis = redis;
        this.prefix = prefix;
    }

    public String key(String key) { return prefix + key; }

    public Future<Response> send(Command command, String... arguments) {
        var request = Request.cmd(command);
        for (String arg : arguments) request.arg(arg);
        return redis.send(request).timeout(5, TimeUnit.SECONDS);
    }

    public Future<Response> eval(String script, List<String> keys, String... arguments) {
        var request = Request.cmd(Command.EVAL).arg(script).arg(keys.size());
        keys.forEach(name -> request.arg(key(name)));
        for (String arg : arguments) request.arg(arg);
        return redis.send(request).timeout(5, TimeUnit.SECONDS);
    }

    public Future<Void> ping() { return send(Command.PING).mapEmpty(); }
}
