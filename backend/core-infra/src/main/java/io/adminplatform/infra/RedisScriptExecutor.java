package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.ErrorType;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RedisScriptExecutor {
    public static final long DEFAULT_TIMEOUT_MS = 5_000L;
    public static final int DEFAULT_MAX_NOSCRIPT_RETRIES = 2;

    private final Redis redis;
    private final String prefix;
    private final long timeoutMs;
    private final int maxNoScriptRetries;
    private final ConcurrentHashMap<String, Future<String>> loading = new ConcurrentHashMap<>();

    public RedisScriptExecutor(Redis redis, String prefix) {
        this(redis, prefix, DEFAULT_TIMEOUT_MS, DEFAULT_MAX_NOSCRIPT_RETRIES);
    }

    public RedisScriptExecutor(Redis redis, String prefix, long timeoutMs, int maxNoScriptRetries) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.prefix = prefix == null ? "" : prefix;
        if (timeoutMs < 0) {
            throw new IllegalArgumentException("timeoutMs must be >= 0");
        }
        if (maxNoScriptRetries < 0) {
            throw new IllegalArgumentException("maxNoScriptRetries must be >= 0");
        }
        this.timeoutMs = timeoutMs;
        this.maxNoScriptRetries = maxNoScriptRetries;
    }

    public String prefix() {
        return prefix;
    }

    public String key(String key) {
        return key == null ? "" : prefix + key;
    }

    public Future<Response> eval(RedisScript script, List<String> keys, String... arguments) {
        Objects.requireNonNull(script, "script");
        List<String> safeKeys = keys == null ? List.of() : keys;
        String[] safeArgs = arguments == null ? new String[0] : arguments;
        List<String> prefixedKeys = new ArrayList<>(safeKeys.size());
        for (String key : safeKeys) {
            prefixedKeys.add(prefixedScriptKey(key));
        }
        return evalAttempt(script, script.sha1(), prefixedKeys, safeArgs, 0);
    }

    private Future<Response> evalAttempt(RedisScript script, String sha, List<String> prefixedKeys,
                                         String[] arguments, int noScriptAttempt) {
        var request = Request.cmd(Command.EVALSHA).arg(sha).arg(prefixedKeys.size());
        for (String key : prefixedKeys) {
            request.arg(key);
        }
        for (String arg : arguments) {
            request.arg(arg);
        }
        return sendWithTimeout(request).recover(cause -> {
            // Only NOSCRIPT guarantees the script did not run; never blindly retry timeouts or unknown outcomes.
            if (!isNoScript(cause) || noScriptAttempt >= maxNoScriptRetries) {
                return Future.failedFuture(cause);
            }
            return loadScript(script).compose(loadedSha ->
                    evalAttempt(script, loadedSha, prefixedKeys, arguments, noScriptAttempt + 1));
        });
    }

    private Future<String> loadScript(RedisScript script) {
        Promise<String> newPromise = null;
        Future<String> inFlight;
        synchronized (loading) {
            inFlight = loading.get(script.sha1());
            if (inFlight == null) {
                newPromise = Promise.promise();
                inFlight = newPromise.future();
                loading.put(script.sha1(), inFlight);
            }
        }
        if (newPromise != null) {
            Promise<String> loadPromise = newPromise;
            var loadRequest = Request.cmd(Command.SCRIPT).arg("LOAD").arg(script.source());
            sendWithTimeout(loadRequest).onComplete(ar -> {
                synchronized (loading) {
                    loading.remove(script.sha1(), loadPromise.future());
                }
                if (ar.succeeded()) {
                    String returned = ar.result() == null ? null : ar.result().toString().trim();
                    String resolvedSha = isSha1Hex(returned) ? returned.toLowerCase(Locale.ROOT) : script.sha1();
                    loadPromise.complete(resolvedSha);
                } else {
                    loadPromise.fail(ar.cause());
                }
            });
        }
        return inFlight;
    }

    private Future<Response> sendWithTimeout(Request request) {
        Future<Response> sent;
        try {
            sent = redis.send(request);
        } catch (Throwable syncFailure) {
            return Future.failedFuture(syncFailure);
        }
        if (sent == null) {
            return Future.failedFuture(new IllegalStateException("Redis.send returned null future"));
        }
        return timeoutMs > 0 ? sent.timeout(timeoutMs, TimeUnit.MILLISECONDS) : sent;
    }

    private String prefixedScriptKey(String key) {
        return (key == null || key.isEmpty()) ? "" : prefix + key;
    }

    public static boolean isNoScript(Throwable cause) {
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getCause()) {
            if (current instanceof ErrorType error && error.is("NOSCRIPT")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String trimmed = message.stripLeading();
                if (trimmed.startsWith("NOSCRIPT") || trimmed.startsWith("-NOSCRIPT")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSha1Hex(String value) {
        if (value == null || value.length() != 40) {
            return false;
        }
        for (int i = 0; i < 40; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }
}
