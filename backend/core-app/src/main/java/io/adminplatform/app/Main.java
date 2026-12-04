package io.adminplatform.app;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.bootstrap.PlatformApplication;
import io.adminplatform.runtime.AppConfig;
import io.vertx.core.Future;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger LOG = LoggerFactory.getLogger(Main.class);
    private Main() {}

    public static void main(String[] args) throws Exception {
        var running = start(AppConfig.load()).toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("admin-shutdown").unstarted(() -> {
            try { running.close().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS); }
            catch (Exception failure) { LOG.error("Shutdown failed", failure); }
        }));
    }

    public static Future<Running> start(AppConfig config) {
        return PlatformApplication.start(config).map(Running::new);
    }

    public static Future<Running> start(AppConfig config, List<AdminExtension> extensions) {
        return PlatformApplication.start(config, extensions).map(Running::new);
    }

    static List<AdminExtension> resolveExtensions(Set<String> enabledFlags, List<AdminExtension> extensions) {
        return PlatformApplication.resolveExtensions(enabledFlags, extensions);
    }

    static Future<Void> stopExtensions(List<AdminExtension> extensions) {
        return PlatformApplication.stopExtensions(extensions);
    }

    public static final class Running {
        private final PlatformApplication.Running delegate;

        private Running(PlatformApplication.Running delegate) {
            this.delegate = delegate;
        }

        public Future<Void> close() {
            return delegate.close();
        }
    }
}
