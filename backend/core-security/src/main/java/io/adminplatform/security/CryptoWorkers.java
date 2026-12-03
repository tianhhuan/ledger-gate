package io.adminplatform.security;

import io.adminplatform.api.ApiException;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.mindrot.jbcrypt.BCrypt;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class CryptoWorkers implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final int cost;

    public CryptoWorkers(int threads, int queue, int cost) {
        this.cost = cost;
        executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queue), Thread.ofPlatform().daemon().name("admin-crypto-", 1).factory());
    }

    public Future<String> hash(String password) {
        return submit(() -> BCrypt.hashpw(password, BCrypt.gensalt(cost)));
    }

    public Future<Boolean> check(String password, String encoded) {
        return submit(() -> {
            String hash = encoded.startsWith("$2b$") || encoded.startsWith("$2y$") ? "$2a$" + encoded.substring(4) : encoded;
            return BCrypt.checkpw(password, hash);
        });
    }

    public <T> Future<T> submit(Callable<T> job) {
        Context context = Vertx.currentContext();
        Promise<T> promise = Promise.promise();
        try {
            executor.execute(() -> {
                try {
                    T value = job.call();
                    complete(context, () -> promise.complete(value));
                } catch (Exception failure) {
                    complete(context, () -> promise.fail(failure));
                }
            });
        } catch (RejectedExecutionException full) {
            promise.fail(new ApiException(429, "TOO_MANY_REQUESTS", "Authentication workers are busy"));
        }
        return promise.future();
    }

    private static void complete(Context context, Runnable completion) {
        if (context == null) completion.run();
        else context.runOnContext(ignored -> completion.run());
    }

    @Override public void close() { executor.shutdown(); }
}
