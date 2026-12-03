package io.adminplatform.http;

import io.adminplatform.api.PageQuery;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.runtime.EventHub;
import io.adminplatform.security.Authentication;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

final class EventStreams {
    private final Authentication auth;
    private final EventHub hub;

    EventStreams(Authentication auth, EventHub hub) {
        this.auth = auth;
        this.hub = hub;
    }

    JsonObject list(PageQuery page) {
        String type = (String) page.filter("type");
        var matches = hub.snapshot().stream().filter(event -> (type == null || type.equals(event.getString("type")))
                        && Listings.matches(page.keyword(), event.getString("type")))
                .sorted(Listings.order(page, "-occurredAt,-id", "occurredAt,id", "id")).toList();
        return page.slice(matches);
    }

    void open(RoutingContext ctx, Identity identity) {
        var lifecycle = RequestLifecycle.get(ctx);
        var response = ctx.response();
        response.setChunked(true).putHeader("Content-Type", "text/event-stream")
                .putHeader("Cache-Control", "no-store").putHeader("X-Accel-Buffering", "no");
        Runnable end = () -> { if (!response.ended() && !response.closed()) response.end(); };
        var subscription = hub.subscribe(Vertx.currentContext(), event -> {
            if (response.ended() || response.closed()) return;
            if (response.writeQueueFull()) {
                end.run();
                return;
            }
            response.write("event: " + event.type() + "\nid: " + event.id() + "\ndata: " + event.json().encode() + "\n\n")
                    .onFailure(ignored -> end.run());
        }, end);
        lifecycle.add(subscription);
        boolean[] pending = {false};
        long heartbeat = ctx.vertx().setPeriodic(2000, ignored -> {
            if (pending[0] || lifecycle.closed()) return;
            pending[0] = true;
            auth.streamIdentity(identity.sessionId()).onComplete(active -> {
                pending[0] = false;
                if (lifecycle.closed()) return;
                if (active.failed() || response.writeQueueFull()) end.run();
                else response.write(": heartbeat\n\n").onFailure(failure -> end.run());
            });
        });
        lifecycle.add(() -> ctx.vertx().cancelTimer(heartbeat));
        response.write(": connected\n\n").onFailure(ignored -> end.run());
    }
}
