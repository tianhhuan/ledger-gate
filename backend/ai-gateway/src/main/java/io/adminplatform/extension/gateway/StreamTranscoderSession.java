package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientResponse;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalStreamEvent.*;

final class StreamTranscoderSession {
    private final GwExchange exchange;
    private final GwUpstreamAdapter.StreamDecoder decoder;
    private final GwStreamEncoder encoder;
    private final long sentNanos;
    private final Runnable cancelUpstream;
    private CanonicalUsage latestUsage;

    StreamTranscoderSession(GwExchange exchange, GwUpstreamAdapter.StreamDecoder decoder,
                            GwStreamEncoder encoder, long sentNanos, Runnable cancelUpstream) {
        this.exchange = exchange;
        this.decoder = decoder;
        this.encoder = encoder;
        this.sentNanos = sentNanos;
        this.cancelUpstream = cancelUpstream;
    }

    Future<Void> acceptChunk(HttpClientResponse upstream, Buffer chunk) {
        return emitEvents(decoder.accept(chunk));
    }

    Future<Void> finish(HttpClientResponse upstream) {
        return emitEvents(decoder.finish()).compose(ignored -> {
            if (!exchange.committed) {
                commitHeaders();
            }
            if (latestUsage != null) {
                exchange.overrideUsage = latestUsage.toPricingUsage();
            }
            return exchange.ctx.response().end();
        });
    }

    private Future<Void> emitEvents(List<CanonicalStreamEvent> events) {
        if (events.isEmpty()) return Future.succeededFuture();
        Buffer combined = Buffer.buffer();
        for (CanonicalStreamEvent event : events) {
            if (event instanceof MessageStart ms && ms.initialUsage() != null) {
                latestUsage = ms.initialUsage();
            } else if (event instanceof UsageUpdate uu) {
                latestUsage = uu.usage();
            }
            Buffer encoded = encoder.encode(event);
            if (encoded.length() > 0) {
                if (exchange.ttft == null && isContentEvent(event)) {
                    exchange.recordTtft(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sentNanos));
                }
                combined.appendBuffer(encoded);
            }
        }
        if (latestUsage != null) {
            exchange.overrideUsage = latestUsage.toPricingUsage();
        }
        if (combined.length() == 0) return Future.succeededFuture();
        if (exchange.ttft == null) {
            exchange.recordTtft(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sentNanos));
        }
        commitHeaders();
        exchange.responseBytes += combined.length();
        return exchange.ctx.response().write(combined).onFailure(failure -> {
            exchange.complete(499, "CLIENT_DISCONNECTED");
            cancelUpstream.run();
        });
    }

    private void commitHeaders() {
        if (exchange.committed) return;
        exchange.committed = true;
        var response = exchange.ctx.response().setStatusCode(200);
        response.putHeader("Content-Type", encoder.contentType());
        response.putHeader("Cache-Control", "no-cache");
        response.setChunked(true);
    }

    private static boolean isContentEvent(CanonicalStreamEvent event) {
        return event instanceof ThinkingDelta || event instanceof TextDelta || event instanceof ToolCallStart;
    }
}
