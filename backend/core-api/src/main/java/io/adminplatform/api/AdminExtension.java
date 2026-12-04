package io.adminplatform.api;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.Set;
import java.util.UUID;

public interface AdminExtension {
    /** Provides a class-specific identity for providers without explicit metadata. */
    default ModuleDescriptor descriptor() {
        Class<?> provider = getClass();
        String key = "extension-" + UUID.nameUUIDFromBytes(provider.getName().getBytes(StandardCharsets.UTF_8));
        String name = provider.getSimpleName();
        return new ModuleDescriptor(key, name.isEmpty() ? provider.getName() : name, "0.0.0", "", List.of());
    }

    /** Initialization order; lower values initialize first and stop last. */
    default int order() { return 0; }

    /** Classpath resource paths of OpenAPI JSON fragments contributed by this extension. */
    default List<String> contractResources() { return List.of(); }

    /** A null flag leaves the extension enabled; a named flag opts in. */
    default String enableFlag() { return null; }

    /** Publishes services before any enabled extension initializes. */
    default void registerServices(ExtensionContext context) {}

    /** Resolves shared services before routes and listeners are collected. */
    default void initialize(ExtensionContext context) {}

    /** Handlers for OpenAPI operations belonging to this extension. */
    default Map<String, Function<RoutingContext, Future<?>>> contractHandlers() { return Map.of(); }

    /** Registers routes outside the admin API. The extension owns authentication for these routes. */
    default void registerRootRoutes(Router rootRouter, ExtensionContext ctx) {}

    /** Releases extension resources before the shared pool and Vert.x runtime stop. */
    default Future<Void> stop() { return Future.succeededFuture(); }

    default Set<String> permissions() { return Set.of(); }
    default List<Route> routes() { return List.of(); }
    default List<Handler<JsonObject>> listeners() { return List.of(); }

    record Route(HttpMethod method, String path, String permission, Handler<RoutingContext> handler) {}
}
