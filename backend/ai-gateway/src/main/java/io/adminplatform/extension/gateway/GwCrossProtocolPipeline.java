package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.util.concurrent.TimeUnit;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GwCrossProtocolPipeline implements CrossProtocolGatewayPipeline {
    private final HttpClient client;

    GwCrossProtocolPipeline(HttpClient client) {
        this.client = client;
    }

    @Override
    public Future<Void> execute(Request request) {
        return Future.failedFuture(new UnsupportedOperationException("Use execute(GwExchange, Target)"));
    }

    Future<Void> execute(GwExchange exchange, Target target) {
        var call = new Call(exchange, target);
        exchange.cancel = call::cancel;
        try {
            call.start();
        } catch (GwProtocolException validationError) {
            exchange.location.failure(validationError);
            exchange.error(validationError.status, validationError.code, validationError.getMessage());
            call.finished.tryComplete();
        } catch (RuntimeException failure) {
            call.fail(failure);
        }
        return call.finished.future();
    }

    private final class Call {
        final GwExchange exchange;
        final Target target;
        final Promise<Void> finished = Promise.promise();
        final GwInboundCodec inboundCodec;
        final GwUpstreamAdapter upstreamAdapter;
        HttpClientRequest request;
        long firstByteTimer = -1;
        long sent;

        Call(GwExchange exchange, Target target) {
            this.exchange = exchange;
            this.target = target;
            this.inboundCodec = GwInboundCodec.forProtocol(exchange.protocol, exchange.isResponsesApi());
            this.upstreamAdapter = GwUpstreamAdapter.forProtocol(target.provider().protocol());
        }

        void start() {
            exchange.transcoded = true;
            if (!upstreamAdapter.supports(exchange.type)) {
                throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL",
                        target.provider().protocol() + " does not support " + exchange.type);
            }
            JsonObject upstreamPayload = switch (exchange.type) {
                case CHAT -> {
                    CanonicalChatRequest req = inboundCodec.decodeChat(exchange.body, exchange.model, exchange.streaming);
                    yield upstreamAdapter.encodeChatRequest(req, target, exchange.route);
                }
                case EMBEDDING -> {
                    CanonicalEmbeddingRequest req = inboundCodec.decodeEmbedding(exchange.body, exchange.model);
                    yield upstreamAdapter.encodeEmbeddingRequest(req, target);
                }
                case IMAGE -> {
                    CanonicalImageRequest req = inboundCodec.decodeImage(exchange.body, exchange.model);
                    yield upstreamAdapter.encodeImageRequest(req, target);
                }
                default -> throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", "Unsupported route type");
            };

            Provider provider = target.provider();
            String pathAndQuery = upstreamAdapter.upstreamPath(exchange.type, target.model(),
                    exchange.streaming, exchange.ctx.request().query());
            Buffer body = upstreamPayload.toBuffer();
            exchange.requestBytes = body.length();
            exchange.responseBytes = 0;
            exchange.parser = null;
            exchange.overrideUsage = null;
            exchange.overrideImages = null;
            exchange.resetTtft();

            var options = new RequestOptions().setMethod(HttpMethod.POST).setFollowRedirects(false)
                    .setAbsoluteURI(provider.baseUrl() + pathAndQuery)
                    .setConnectTimeout(provider.timeoutMs()).setIdleTimeout(provider.timeoutMs())
                    .setHeaders(GwFastPath.requestHeaders(exchange, provider));
            exchange.diagnostics.connecting();
            exchange.location.stage = "CONNECT";
            firstByteTimer = exchange.ctx.vertx().setTimer(provider.timeoutMs(), id -> {
                if (finished.future().isComplete()) return;
                exchange.location.timeout();
                fail(new GwFastPath.UpstreamError(504));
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
                if (status >= 500) fail(new GwFastPath.UpstreamError(status));
                else GwUpstreamFailure.read(upstream, target.provider().id()).onSuccess(failure ->
                        fail(new GwFastPath.UpstreamError(status, upstream.getHeader("Retry-After"), failure)));
                return;
            }
            if (status >= 400) {
                completeAttempt();
                upstream.body().onComplete(bodyResult -> {
                    String msg = "Upstream returned HTTP " + status;
                    if (bodyResult.succeeded()) {
                        try {
                            JsonObject errJson = bodyResult.result().toJsonObject();
                            JsonObject errObj = errJson.getJsonObject("error");
                            if (errObj != null && errObj.getString("message") != null) {
                                msg = errObj.getString("message");
                            }
                        } catch (RuntimeException ignored) {}
                    }
                    exchange.error(status, "UPSTREAM_HTTP_ERROR", msg);
                    finished.tryComplete();
                });
                return;
            }

            if (exchange.streaming) {
                handleStream(upstream);
            } else {
                handleUnary(upstream);
            }
        }

        private void handleStream(HttpClientResponse upstream) {
            boolean includeUsage = true;
            if (exchange.protocol == Protocol.OPENAI && !exchange.isResponsesApi()) {
                Object opts = exchange.body.getValue("stream_options");
                if (opts instanceof JsonObject so && Boolean.FALSE.equals(so.getBoolean("include_usage"))) {
                    includeUsage = false;
                }
            }
            boolean geminiAltSse = exchange.protocol == Protocol.GEMINI
                    && "sse".equals(exchange.ctx.queryParams().get("alt"));
            var encoder = GwStreamEncoder.create(exchange.protocol, exchange.isResponsesApi(),
                    exchange.model, includeUsage, geminiAltSse);
            var decoder = upstreamAdapter.newStreamDecoder(target.model());
            exchange.parser = new GwUsageParser(target.provider().protocol(), true, false);
            var session = new StreamTranscoderSession(exchange, decoder, encoder, sent, this::cancel);

            upstream.pause();
            upstream.exceptionHandler(this::fail);
            upstream.handler(chunk -> {
                if (finished.future().isComplete() || exchange.done() || chunk.length() == 0) return;
                exchange.diagnostics.first();
                completeAttempt();
                upstream.pause();
                exchange.parser.accept(chunk);
                transcode(() -> session.acceptChunk(upstream, chunk)).onComplete(res -> {
                    if (res.succeeded() && !finished.future().isComplete() && !exchange.done()) {
                        upstream.resume();
                    } else if (res.failed()) {
                        fail(res.cause());
                    }
                });
            });
            upstream.endHandler(ignored -> {
                if (finished.future().isComplete() || exchange.done()) return;
                completeAttempt();
                transcode(() -> session.finish(upstream)).onComplete(res -> {
                    if (res.failed() && !exchange.done() && "RESPONSE_TRANSCODE".equals(exchange.location.stage)) {
                        fail(res.cause());
                        return;
                    }
                    if (!exchange.done()) {
                        if (res.succeeded()) exchange.complete(200, null);
                        else exchange.complete(499, "CLIENT_DISCONNECTED");
                    }
                    if (res.succeeded()) finished.tryComplete();
                    else finished.tryFail(res.cause());
                });
            });
            upstream.resume();
        }

        private Future<Void> transcode(java.util.function.Supplier<Future<Void>> action) {
            try {
                return action.get();
            } catch (RuntimeException error) {
                exchange.location.stage = "RESPONSE_TRANSCODE";
                return Future.failedFuture(error);
            }
        }

        private void handleUnary(HttpClientResponse upstream) {
            Buffer body = Buffer.buffer();
            upstream.pause();
            upstream.exceptionHandler(this::fail);
            upstream.handler(chunk -> {
                if (finished.future().isComplete() || exchange.done() || chunk.length() == 0) return;
                exchange.diagnostics.first();
                if (exchange.ttft == null) {
                    completeAttempt();
                    exchange.recordTtft(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent));
                }
                body.appendBuffer(chunk);
            });
            upstream.endHandler(ignored -> {
                if (finished.future().isComplete() || exchange.done()) return;
                completeAttempt();
                try {
                    exchange.location.stage = "RESPONSE_TRANSCODE";
                    JsonObject upstreamJson = body.toJsonObject();
                    JsonObject outJson = switch (exchange.type) {
                        case CHAT -> {
                            CanonicalChatResponse resp = upstreamAdapter.decodeChatResponse(upstreamJson, target.model());
                            if (resp.usage() != null) exchange.overrideUsage = resp.usage().toPricingUsage();
                            yield inboundCodec.encodeChatResponse(resp, exchange.model);
                        }
                        case EMBEDDING -> {
                            CanonicalEmbeddingResponse resp = upstreamAdapter.decodeEmbeddingResponse(upstreamJson, target.model());
                            if (resp.usage() != null) exchange.overrideUsage = resp.usage().toPricingUsage();
                            yield inboundCodec.encodeEmbeddingResponse(resp, exchange.model);
                        }
                        case IMAGE -> {
                            CanonicalImageResponse resp = upstreamAdapter.decodeImageResponse(upstreamJson, target.model());
                            exchange.overrideImages = (long) resp.images().size();
                            yield inboundCodec.encodeImageResponse(resp, exchange.model);
                        }
                        default -> throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", "Unsupported route type");
                    };
                    Buffer outBuf = outJson.toBuffer();
                    exchange.responseBytes = outBuf.length();
                    exchange.committed = true;
                    exchange.ctx.response().setStatusCode(200)
                            .putHeader("Content-Type", "application/json")
                            .end(outBuf).onComplete(res -> {
                                if (!exchange.done()) {
                                    if (res.succeeded()) exchange.complete(200, null);
                                    else exchange.complete(499, "CLIENT_DISCONNECTED");
                                }
                                finished.tryComplete();
                            });
                } catch (RuntimeException failure) {
                    fail(failure);
                }
            });
            upstream.resume();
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
            finished.tryFail(new GwFastPath.UpstreamError(499));
            if (request != null) request.reset();
        }
    }
}
