package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis distributed lock backed by SET NX PX and atomic Lua token verification on unlock.
 */
public final class RedisDistributedLock {
    private static final RedisScript UNLOCK_SCRIPT = RedisScript.of("infra-unlock",
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end");

    private final Redis redis;
    private final RedisScriptExecutor scripts;

    public RedisDistributedLock(Redis redis) {
        this(redis, new RedisScriptExecutor(Objects.requireNonNull(redis, "redis"), ""));
    }

    public RedisDistributedLock(Redis redis, RedisScriptExecutor scripts) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.scripts = Objects.requireNonNull(scripts, "scripts");
    }

    /**
     * Attempts to acquire an exclusive lease for {@code key} with {@code ttlMs} expiration.
     */
    public Future<Optional<LockLease>> tryAcquire(String key, long ttlMs) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Lock key must not be blank");
        }
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("Lock TTL must be positive");
        }
        String token = UUID.randomUUID().toString();
        String fullKey = scripts.key(key);
        return redis.send(Request.cmd(Command.SET).arg(fullKey).arg(token).arg("NX").arg("PX").arg(Long.toString(ttlMs)))
                .map(response -> response == null ? Optional.empty() : Optional.of(new LockLease(key, token)));
    }

    /**
     * Exclusive lock lease tied to a unique acquisition token.
     */
    public final class LockLease {
        private final String key;
        private final String token;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private LockLease(String key, String token) {
            this.key = key;
            this.token = token;
        }

        public String key() {
            return key;
        }

        public String token() {
            return token;
        }

        /**
         * Releases the lock if still owned by this lease token. Idempotent across repeated calls.
         */
        public Future<Void> release() {
            if (!released.compareAndSet(false, true)) {
                return Future.succeededFuture();
            }
            return scripts.eval(UNLOCK_SCRIPT, List.of(key), token)
                    .<Void>mapEmpty();
        }
    }
}
