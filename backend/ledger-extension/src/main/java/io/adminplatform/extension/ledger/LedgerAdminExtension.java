package io.adminplatform.extension.ledger;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.ModuleDescriptor;
import io.adminplatform.runtime.Events;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LedgerAdminExtension implements AdminExtension {
    private static final Logger LOG = LoggerFactory.getLogger(LedgerAdminExtension.class);
    private static final String INTERVAL = "APP_LEDGER_EXTENSION_HOLD_EXPIRY_MS";

    private Vertx vertx;
    private LedgerFacade facade;
    private Events events;
    private LedgerHttp http;
    private Long timer;
    private Future<Integer> expiry;

    @Override
    public ModuleDescriptor descriptor() {
        return new ModuleDescriptor("ledger", "Ledger Engine", "1.6.0",
                "Double-entry programmable ledger engine", List.of("core"));
    }

    @Override
    public String enableFlag() {
        return "APP_LEDGER_EXTENSION_ENABLED";
    }

    @Override
    public void registerServices(ExtensionContext context) {
        facade = new LedgerFacade(context.getService(Pool.class).orElseThrow());
        context.registerService(LedgerFacade.class, facade);
        LOG.info("LedgerAdminExtension registered LedgerFacade");
    }

    @Override
    public void initialize(ExtensionContext context) {
        long interval = Long.parseLong(context.setting(INTERVAL).orElse("60000"));
        if (interval < 1) throw new IllegalArgumentException(INTERVAL + " must be positive");
        vertx = context.getService(Vertx.class).orElseThrow();
        events = new Events(vertx);
        var pool = context.getService(Pool.class).orElseThrow();
        var periods = new LedgerPeriodService(pool);
        var rules = new PostingRuleRepository(pool);
        http = new LedgerHttp(facade, new PostingRuleService(rules, facade, periods), periods);
        timer = vertx.setPeriodic(interval, this::expire);
        LOG.info("LedgerAdminExtension registered {} operations", http.handlers().size());
    }

    @Override
    public Map<String, Function<RoutingContext, Future<?>>> contractHandlers() {
        return http.handlers();
    }

    private synchronized void expire(long timerId) {
        if (timer == null || timer.longValue() != timerId || expiry != null) return;
        long started = System.nanoTime();
        expiry = facade.holds().expireOverdueHolds(100).map(released -> {
            if (released > 0) {
                LOG.info("Released {} expired ledger holds", released);
                events.audit(new JsonObject().put("actorUsername", "system").put("module", "ledger")
                        .put("action", "ledger.hold.auto_expire").put("status", "SUCCESS").put("targetType", "ledger")
                        .put("summary", "Released expired ledger holds").put("requestId", UUID.randomUUID().toString())
                        .put("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                        .put("detailJson", new JsonObject().put("releasedCount", released)));
            }
            return released;
        });
        expiry.onComplete(result -> {
            if (result.failed()) LOG.warn("Ledger hold expiry failed", result.cause());
            synchronized (this) {
                expiry = null;
            }
        });
    }

    @Override
    public synchronized Future<Void> stop() {
        if (timer != null) {
            vertx.cancelTimer(timer);
            timer = null;
        }
        return expiry == null ? Future.succeededFuture() : expiry.mapEmpty();
    }
}
