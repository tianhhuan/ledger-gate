package io.adminplatform.extension.demo;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.ModuleDescriptor;
import io.adminplatform.runtime.Events;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class DemoNoteExtension implements AdminExtension {
    private static final Logger LOG = LoggerFactory.getLogger(DemoNoteExtension.class);
    private static final String READ = "sys:demo-note:read";

    @Override
    public ModuleDescriptor descriptor() {
        return new ModuleDescriptor("demo-note", "Demo Notes", "1.6.0",
                "Example administration extension", List.of("core"));
    }

    @Override public String enableFlag() { return "APP_DEMO_EXTENSION_ENABLED"; }

    @Override public Set<String> permissions() { return Set.of(READ); }

    @Override public List<Route> routes() {
        return List.of(new Route(HttpMethod.GET, "/api/v1/extensions/demo-note", READ, this::read));
    }

    @Override public List<Handler<JsonObject>> listeners() {
        return List.of(event -> {
            if ("demo.readdemonote".equals(event.getString("type")))
                LOG.atDebug().addKeyValue("requestId", event.getJsonObject("data").getString("requestId"))
                        .log("Demo note read event received");
        });
    }

    private void read(RoutingContext ctx) {
        Identity identity = ctx.get("identity");
        String requestId = ctx.get("requestId");
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - (long) ctx.get("startedAt"));
        new Events(ctx.vertx()).audit(new JsonObject()
                .put("actorUserId", identity.actor().id()).put("actorUsername", identity.actor().username())
                .put("module", "demo").put("action", "readDemoNote").put("targetType", "demo-note")
                .put("summary", "Read demo note").put("requestId", requestId).put("status", "SUCCESS")
                .put("durationMs", durationMs));
        ctx.response().putHeader("Cache-Control", "no-store");
        ctx.json(new JsonObject().put("title", "示例便签").put("content", "通过 AdminExtension 挂载的只读便签。"));
    }
}
