package io.adminplatform.extension.ledger;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LedgerAdminExtension implements AdminExtension {
    private static final Logger LOG = LoggerFactory.getLogger(LedgerAdminExtension.class);
    private static final String INTERVAL = "APP_LEDGER_EXTENSION_HOLD_EXPIRY_MS";

    private Vertx vertx;
    private LedgerFacade facade;
    private LedgerHttp http;
    private Long timer;
    private Future<Integer> expiry;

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
        http = new LedgerHttp(facade);
        timer = vertx.setPeriodic(interval, this::expire);
        LOG.info("LedgerAdminExtension registered {} operations", http.handlers().size());
    }

    @Override
    public Map<String, Function<RoutingContext, Future<?>>> contractHandlers() {
        return http.handlers();
    }

    private synchronized void expire(long timerId) {
        if (timer == null || timer.longValue() != timerId || expiry != null) return;
        expiry = facade.holds().expireOverdueHolds(100);
        expiry.onComplete(result -> {
            if (result.failed()) LOG.warn("Ledger hold expiry failed", result.cause());
            else if (result.result() > 0) LOG.info("Released {} expired ledger holds", result.result());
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
