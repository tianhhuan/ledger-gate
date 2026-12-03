package io.adminplatform.http;

import io.vertx.ext.web.RoutingContext;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;

final class RequestLifecycle {
    private static final String KEY = RequestLifecycle.class.getName();
    private final ArrayList<Runnable> actions = new ArrayList<>();
    private boolean closed;

    static RequestLifecycle install(RoutingContext ctx) {
        var lifecycle = new RequestLifecycle();
        ctx.put(KEY, lifecycle);
        ctx.addEndHandler(ignored -> lifecycle.close());
        return lifecycle;
    }

    static RequestLifecycle get(RoutingContext ctx) { return ctx.get(KEY); }

    void add(Runnable action) {
        if (closed) action.run();
        else actions.add(action);
    }

    boolean closed() { return closed; }

    private void close() {
        if (closed) return;
        closed = true;
        for (Runnable action : actions) {
            try { action.run(); }
            catch (RuntimeException failure) { LoggerFactory.getLogger(RequestLifecycle.class).warn("Request cleanup failed", failure); }
        }
        actions.clear();
    }
}
