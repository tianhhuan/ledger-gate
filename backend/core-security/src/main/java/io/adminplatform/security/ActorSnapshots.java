package io.adminplatform.security;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.IdentityDirectory;
import io.adminplatform.infra.RedisScript;
import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

final class ActorSnapshots {
    private static final String EPOCH = "rbac:epoch";
    private static final String MUTATIONS = "rbac:mutations";
    private static final int CAPACITY = 4096;
    private static final RedisScript STATE = RedisScript.of("actor-snapshots-state", """
            return {redis.call('GET', KEYS[1]) or '0', redis.call('HLEN', KEYS[2])}
            """);
    private static final RedisScript COMPLETE = RedisScript.of("actor-snapshots-complete", """
            redis.call('INCR', KEYS[1])
            redis.call('HDEL', KEYS[2], ARGV[1])
            return 1
            """);
    private record Entry(String epoch, Actor actor) {}
    private record State(String epoch, boolean changing) {}

    private final IdentityDirectory directory;
    private final RedisStore redis;
    private final LinkedHashMap<String, Entry> cache = new LinkedHashMap<>(64, 0.75f, true);

    ActorSnapshots(IdentityDirectory directory, RedisStore redis) {
        this.directory = directory;
        this.redis = redis;
    }

    Future<Actor> get(Sessions.Session session) {
        return directory.activeVersion(session.userId()).compose(version -> {
            if (!session.version().equals(version)) throw ApiException.unauthorized();
            return state().compose(state -> load(session, state));
        });
    }

    private Future<Actor> load(Sessions.Session session, State state) {
        Entry entry;
        synchronized (cache) { entry = cache.get(session.userId()); }
        if (!state.changing() && entry != null && state.epoch().equals(entry.epoch())
                && session.version().equals(entry.actor().authVersion())) return Future.succeededFuture(entry.actor());
        return directory.actor(session.userId()).compose(actor -> {
            if (!session.version().equals(actor.authVersion())) throw ApiException.unauthorized();
            return state().compose(current -> {
                if (!state.epoch().equals(current.epoch())) return load(session, current);
                if (!state.changing() && !current.changing()) {
                    synchronized (cache) {
                        cache.put(session.userId(), new Entry(current.epoch(), actor));
                        if (cache.size() > CAPACITY) cache.pollFirstEntry();
                    }
                }
                return Future.succeededFuture(actor);
            });
        });
    }

    private Future<State> state() {
        return redis.eval(STATE, List.of(EPOCH, MUTATIONS))
                .map(value -> new State(value.get(0).toString(), value.get(1).toInteger() != 0));
    }

    <T> Future<T> change(Supplier<Future<T>> mutation) {
        String id = UUID.randomUUID().toString();
        // Readers bypass cache while a SQL write is in flight or its post-commit invalidation is unconfirmed.
        return redis.send(Command.HSET, redis.key(MUTATIONS), id, "1").compose(ignored ->
                Future.succeededFuture().compose(start -> mutation.get()).eventually(() ->
                        redis.eval(COMPLETE, List.of(EPOCH, MUTATIONS), id).mapEmpty()));
    }
}
