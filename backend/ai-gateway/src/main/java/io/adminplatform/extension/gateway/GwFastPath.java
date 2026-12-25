package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GwFastPath {
    private static final Set<String> HOP = Set.of("connection", "keep-alive", "proxy-connection", "proxy-authorization",
            "proxy-authenticate", "te", "trailer", "transfer-encoding", "upgrade");
    private static final Set<String> REQUEST_ONLY = Set.of("authorization", "x-api-key", "x-goog-api-key", "host",
            "content-length", "content-encoding", "accept-encoding", "expect", "cookie", "x-gw-affinity-key");
    private final HttpClient client;

    GwFastPath(HttpClient client) { this.client = client; }

    Future<Void> execute(GwExchange exchange, Target target) {
        var call = new Call(exchange, target);
        exchange.cancel = call::cancel;
        try {
            call.start();
        } catch (RuntimeException failure) {
            call.fail(failure);
        }
        return call.finished.future();
    }

    private final class Call {
        private static final int MAX_STT_JSON_BYTES = 2 * 1024 * 1024;
        final GwExchange exchange;
        final Target target;
        final Promise<Void> finished = Promise.promise();
        HttpClientRequest request;
        long firstByteTimer = -1;
        long sent;
        Buffer sttJsonBuffer;

        Call(GwExchange exchange, Target target) {
            this.exchange = exchange;
            this.target = target;
        }

        void start() {
            Provider provider = target.provider();
            boolean gemini = provider.protocol() == Protocol.GEMINI;
            String path = gemini ? "/v1beta/models/" + URLEncoder.encode(target.model(), StandardCharsets.UTF_8)
                    .replace("+", "%20") + ":" + exchange.action : exchange.ctx.normalizedPath();
            Buffer body;
            String contentType;
            if (exchange.type == RouteType.AUDIO_STT && exchange.multipartRewriter != null) {
                body = exchange.multipartRewriter.rewriteModel(target.model());
                contentType = exchange.multipartRewriter.contentType();
            } else {
                var payload = exchange.body.copy();
                if (!gemini) payload.put("model", target.model());
                if (provider.protocol() == Protocol.OPENAI && exchange.type == RouteType.CHAT
                        && !exchange.isResponsesApi()) {
                    GwUpstreamParams.apply(payload, target);
                    if (exchange.streaming && provider.injectStreamUsage()) {
                        Object options = payload.getValue("stream_options");
                        if (options == null) payload.put("stream_options", new JsonObject().put("include_usage", true));
                        else if (options instanceof JsonObject streamOptions && !streamOptions.containsKey("include_usage")) {
                            streamOptions.put("include_usage", true);
                        }
                    }
                }
                body = payload.toBuffer();
                contentType = "application/json";
            }
            exchange.requestBytes = body.length();
            exchange.responseBytes = 0;
            exchange.parser = null;
            exchange.overrideUsage = null;
            exchange.audioDurationMs = null;
            exchange.audioDurationEstimated = false;
            exchange.resetTtft();
            sttJsonBuffer = null;
            var headers = requestHeaders(exchange, provider);
            headers.set("Content-Type", contentType);
            var options = new RequestOptions().setMethod(HttpMethod.POST).setFollowRedirects(false)
                    .setAbsoluteURI(provider.baseUrl() + path + forwardQuery(exchange.ctx.request().query()))
                    .setConnectTimeout(provider.timeoutMs()).setIdleTimeout(provider.timeoutMs())
                    .setHeaders(headers);
            exchange.diagnostics.connecting();
            exchange.location.stage = "CONNECT";
            firstByteTimer = exchange.ctx.vertx().setTimer(provider.timeoutMs(), id -> {
                if (finished.future().isComplete()) return;
                exchange.location.timeout();
                fail(new UpstreamError(504));
            });
            client.request(options).onComplete(result -> {
                if (result.failed()) {
                    fail(result.cause());
                    return;
                }
                request = result.result();
                if (finished.future().isComplete()) {
                    request.reset();
                    return;
                }
                exchange.diagnostics.sent();
                exchange.location.stage = "WAIT_RESPONSE";
                sent = System.nanoTime();
                request.exceptionHandler(this::fail).send(body).onSuccess(this::receive).onFailure(this::fail);
            });
        }

        void receive(HttpClientResponse upstream) {
            if (finished.future().isComplete()) return;
            int status = upstream.statusCode();
            exchange.diagnostics.headers();
            exchange.location.received(status);
            if (GwKeyCooldownTracker.isKeyFailure(status) || status >= 500) {
                completeAttempt();
                if (status >= 500) fail(new UpstreamError(status));
                else GwUpstreamFailure.read(upstream, target.provider().id()).onSuccess(failure ->
                        fail(new UpstreamError(status, upstream.getHeader("Retry-After"), failure)));
                return;
            }
            String mime = upstream.getHeader("content-type");
            String lowerMime = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
            boolean isSse = lowerMime.startsWith("text/event-stream");
            boolean isJson = lowerMime.contains("application/json");
            if (exchange.type == RouteType.AUDIO_STT) {
                exchange.parser = null;
                if (status >= 200 && status < 300 && isJson) {
                    sttJsonBuffer = Buffer.buffer();
                }
            } else if (exchange.type == RouteType.AUDIO_TTS) {
                exchange.parser = (isJson || isSse) ? new GwUsageParser(exchange.protocol, isSse, false) : null;
            } else {
                exchange.parser = new GwUsageParser(exchange.protocol,
                        isSse || exchange.protocol == Protocol.GEMINI && "sse".equals(exchange.ctx.queryParams().get("alt")),
                        exchange.type == RouteType.IMAGE);
            }
            upstream.pause();
            upstream.exceptionHandler(this::fail);
            upstream.endHandler(ignored -> {
                if (finished.future().isComplete() || exchange.done()) return;
                completeAttempt();
                if (exchange.type == RouteType.AUDIO_STT && status >= 200 && status < 300) {
                    finalizeSttTelemetry();
                }
                commit(upstream, false);
                exchange.ctx.response().end().onComplete(result -> {
                    if (!exchange.done()) {
                        if (result.succeeded()) exchange.complete(status, status >= 400 ? "UPSTREAM_HTTP_ERROR" : null);
                        else exchange.complete(499, "CLIENT_DISCONNECTED");
                    }
                    finished.tryComplete();
                });
            });
            upstream.handler(chunk -> {
                if (finished.future().isComplete() || exchange.done() || chunk.length() == 0) return;
                exchange.diagnostics.first();
                if (exchange.ttft == null) {
                    completeAttempt();
                    exchange.recordTtft(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent),
                            status >= 200 && status < 300);
                    commit(upstream, true);
                }
                exchange.responseBytes += chunk.length();
                if (exchange.parser != null) {
                    exchange.parser.accept(chunk);
                }
                if (sttJsonBuffer != null && sttJsonBuffer.length() + chunk.length() <= MAX_STT_JSON_BYTES) {
                    sttJsonBuffer.appendBuffer(chunk);
                } else if (sttJsonBuffer != null) {
                    sttJsonBuffer = null;
                }
                upstream.pause();
                exchange.ctx.response().write(chunk).onComplete(result -> {
                    if (result.succeeded() && !finished.future().isComplete()) upstream.resume();
                    else if (result.failed()) {
                        exchange.complete(499, "CLIENT_DISCONNECTED");
                        cancel();
                    }
                });
            });
            upstream.resume();
        }

        private void finalizeSttTelemetry() {
            Buffer buf = sttJsonBuffer;
            sttJsonBuffer = null;
            if (buf != null && buf.length() > 0) {
                try {
                    JsonObject json = buf.toJsonObject();
                    if (json.getValue("usage") instanceof JsonObject u) {
                        if (u.getValue("seconds") instanceof Number sec) {
                            exchange.audioDurationMs = toDurationMs(sec.doubleValue());
                        } else {
                            var normalized = GwUsageNormalizer.decode(Protocol.OPENAI, u);
                            if (normalized != null) exchange.overrideUsage = normalized.toPricingUsage();
                        }
                    }
                    if (exchange.audioDurationMs == null && json.getValue("duration") instanceof Number dur) {
                        exchange.audioDurationMs = toDurationMs(dur.doubleValue());
                    }
                } catch (RuntimeException ignored) {
                    // Fall back to audio header estimation if JSON is malformed.
                }
            }
            if (exchange.audioDurationMs == null && exchange.multipartRewriter != null
                    && "PER_AUDIO_SECOND".equals(exchange.route.price().mode())) {
                var est = exchange.multipartRewriter.estimateAudioDurationMs();
                exchange.audioDurationMs = est.durationMs();
                exchange.audioDurationEstimated = est.estimated();
            }
        }

        private static int toDurationMs(double seconds) {
            if (seconds <= 0.0) return 0;
            return (int) Math.min(Integer.MAX_VALUE, Math.round(seconds * 1000.0));
        }

        void commit(HttpClientResponse upstream, boolean hasBody) {
            if (exchange.committed) return;
            exchange.committed = true;
            var response = exchange.ctx.response().setStatusCode(upstream.statusCode());
            var blocked = stripped(upstream.headers());
            blocked.addAll(Set.of("x-request-id", "traceparent", "set-cookie"));
            upstream.headers().forEach(entry -> {
                if (!blocked.contains(entry.getKey().toLowerCase(Locale.ROOT))) response.headers().add(entry.getKey(), entry.getValue());
            });
            if (hasBody && !response.headers().contains("Content-Length")) response.setChunked(true);
        }

        void completeAttempt() {
            if (firstByteTimer != -1) exchange.ctx.vertx().cancelTimer(firstByteTimer);
            firstByteTimer = -1;
        }

        void fail(Throwable failure) {
            if (finished.future().isComplete()) return;
            completeAttempt();
            finished.tryFail(failure);
            if (request != null) request.reset();
        }

        void cancel() {
            if (finished.future().isComplete()) return;
            completeAttempt();
            finished.tryFail(new UpstreamError(499));
            if (request != null) request.reset();
        }
    }

    static MultiMap requestHeaders(GwExchange exchange, Provider provider) {
        var in = exchange.ctx.request().headers();
        var headers = MultiMap.caseInsensitiveMultiMap();
        var blocked = stripped(in);
        blocked.addAll(REQUEST_ONLY);
        in.forEach(entry -> {
            if (!blocked.contains(entry.getKey().toLowerCase(Locale.ROOT))) headers.add(entry.getKey(), entry.getValue());
        });
        provider.headers().forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP.contains(lower) || REQUEST_ONLY.contains(lower)) return;
            if (!GwSessionHeaders.dynamic(value)) headers.set(name, value);
            else if (exchange.sessionId != null) headers.set(name, exchange.sessionId);
            else headers.remove(name);
        });
        headers.set("Content-Type", "application/json").set("Accept-Encoding", "identity");
        switch (provider.protocol()) {
            case OPENAI -> headers.set("Authorization", "Bearer " + exchange.providerKey.apiKey());
            case ANTHROPIC -> {
                headers.set("x-api-key", exchange.providerKey.apiKey());
                String version = in.get("anthropic-version");
                if (version != null) headers.set("anthropic-version", version);
                else if (!headers.contains("anthropic-version")) headers.set("anthropic-version", "2023-06-01");
                if (in.contains("anthropic-beta")) headers.set("anthropic-beta", in.getAll("anthropic-beta"));
            }
            case GEMINI -> headers.set("x-goog-api-key", exchange.providerKey.apiKey());
        }
        GwHttpSupport.forwardRequestContext(exchange.ctx, headers);
        return headers.set("traceparent", exchange.diagnostics.traceparent(headers.get("traceparent")));
    }

    private static Set<String> stripped(MultiMap headers) {
        var blocked = new HashSet<>(HOP);
        for (String value : headers.getAll("Connection")) {
            for (String name : value.split(",")) blocked.add(name.strip().toLowerCase(Locale.ROOT));
        }
        return blocked;
    }

    static String forwardQuery(String query) {
        if (query == null || query.isEmpty()) return "";
        var retained = new ArrayList<String>();
        for (String part : query.split("[&;]")) {
            int end = part.indexOf('=');
            String name = URLDecoder.decode(end < 0 ? part : part.substring(0, end), StandardCharsets.UTF_8);
            if (!"key".equalsIgnoreCase(name) && !part.isEmpty()) retained.add(part);
        }
        return retained.isEmpty() ? "" : "?" + String.join("&", retained);
    }

    static final class UpstreamError extends RuntimeException {
        final int status;
        final String retryAfter;
        final GwUpstreamFailure failure;

        UpstreamError(int status) { this(status, null); }

        UpstreamError(int status, String retryAfter) {
            this(status, retryAfter, GwUpstreamFailure.classify(0, status, null));
        }

        UpstreamError(int status, String retryAfter, GwUpstreamFailure failure) {
            super("Upstream status " + status);
            this.status = status;
            this.retryAfter = retryAfter;
            this.failure = failure;
        }
    }
}
