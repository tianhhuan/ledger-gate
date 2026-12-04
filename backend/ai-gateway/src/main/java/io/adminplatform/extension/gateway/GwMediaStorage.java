package io.adminplatform.extension.gateway;

import io.adminplatform.infra.LocalFileStorage;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Provider;

/**
 * Dual-mode media content delivery (LOCAL_CACHE with 24h TTL & PROXY streaming).
 */
final class GwMediaStorage {
    record CacheResult(String relativePath, String mimeType, long sizeBytes, Instant expiresAt) {}

    private final HttpClient client;
    private final String mode;
    private final LocalFileStorage localStorage;
    private final long cacheTtlSeconds;

    GwMediaStorage(Vertx vertx, HttpClient client, String mode, Path cacheDir, long cacheTtlSeconds) {
        this.client = client;
        this.mode = "PROXY".equalsIgnoreCase(mode) ? "PROXY" : "LOCAL_CACHE";
        this.localStorage = new LocalFileStorage(vertx, cacheDir);
        this.cacheTtlSeconds = Math.max(1L, cacheTtlSeconds);
    }

    String mode() { return mode; }

    Path cacheDir() { return localStorage.baseDir(); }

    long cacheTtlSeconds() { return cacheTtlSeconds; }

    static Path resolveSafePath(Path baseDir, String relativeName) {
        return LocalFileStorage.resolveSafePath(baseDir, relativeName);
    }

    Future<CacheResult> downloadToCache(Protocol upstreamProtocol, Provider provider, String upstreamTaskId,
                                        String upstreamContentUrl, String inlineBase64, String inlineMime) {
        Instant expiresAt = Instant.now().plusSeconds(cacheTtlSeconds);
        if (inlineBase64 != null && !inlineBase64.isBlank()) {
            String mime = inlineMime == null || inlineMime.isBlank() ? "image/png" : inlineMime;
            String filename = UUID.randomUUID().toString().replace("-", "") + extensionForMime(mime);
            byte[] bytes = Base64.getDecoder().decode(inlineBase64);
            return localStorage.write(filename, Buffer.buffer(bytes))
                    .map(ignored -> new CacheResult(filename, mime, bytes.length, expiresAt));
        }

        String url = resolveContentUrl(upstreamProtocol, provider, upstreamTaskId, upstreamContentUrl);
        if (url == null) {
            return Future.failedFuture(new GwProtocolException(502, "CONTENT_UNAVAILABLE",
                    "Upstream completed without a downloadable content URL"));
        }
        return localStorage.ensureDirectory().compose(ignored -> {
            Promise<CacheResult> promise = Promise.promise();
            RequestOptions opts = new RequestOptions()
                    .setMethod(HttpMethod.GET)
                    .setFollowRedirects(false)
                    .setAbsoluteURI(url)
                    .setConnectTimeout(provider.timeoutMs())
                    .setIdleTimeout(provider.timeoutMs())
                    .setHeaders(contentHeaders(provider, url));
            client.request(opts).onFailure(promise::tryFail).onSuccess(req ->
                    req.exceptionHandler(promise::tryFail)
                            .send()
                            .onFailure(promise::tryFail)
                            .onSuccess(resp -> {
                                if (resp.statusCode() >= 400) {
                                    promise.tryFail(new GwProtocolException(502, "CONTENT_UNAVAILABLE",
                                            "Upstream content download returned HTTP " + resp.statusCode()));
                                    return;
                                }
                                resp.pause();
                                String mime = resp.getHeader("Content-Type");
                                if (mime == null || mime.isBlank()) {
                                    mime = "application/octet-stream";
                                }
                                String filename = UUID.randomUUID().toString().replace("-", "") + extensionForMime(mime);
                                String finalMime = mime;
                                localStorage.openWrite(filename)
                                        .onFailure(err -> {
                                            resp.resume();
                                            promise.tryFail(err);
                                        })
                                        .onSuccess(file -> {
                                            long[] size = {0L};
                                            resp.handler(buf -> {
                                                size[0] += buf.length();
                                                file.write(buf);
                                            });
                                            resp.exceptionHandler(err -> file.close().onComplete(v -> promise.tryFail(err)));
                                            resp.endHandler(v -> file.flush().compose(f -> file.close())
                                                    .onSuccess(closed -> promise.tryComplete(
                                                            new CacheResult(filename, finalMime, size[0], expiresAt)))
                                                    .onFailure(promise::tryFail));
                                            resp.resume();
                                        });
                            }));
            return promise.future();
        });
    }

    Future<Void> serveLocalFile(RoutingContext ctx, String relativePath, String mimeType) {
        Path target;
        try {
            target = localStorage.resolve(relativePath);
        } catch (IllegalArgumentException bad) {
            ctx.response().setStatusCode(404).end();
            return Future.succeededFuture();
        }
        return localStorage.exists(relativePath).compose(exists -> {
            if (!exists) {
                ctx.response().setStatusCode(404).end();
                return Future.succeededFuture();
            }
            HttpServerResponse response = ctx.response();
            if (mimeType != null && !mimeType.isBlank()) {
                response.putHeader("Content-Type", mimeType);
            }
            response.putHeader("Cache-Control", "private, no-store");
            return response.sendFile(target.toString());
        });
    }

    Future<Void> proxyToClient(RoutingContext ctx, Protocol upstreamProtocol, Provider provider,
                               String upstreamTaskId, String upstreamContentUrl) {
        String url = resolveContentUrl(upstreamProtocol, provider, upstreamTaskId, upstreamContentUrl);
        if (url == null) {
            ctx.response().setStatusCode(404).end();
            return Future.succeededFuture();
        }
        Promise<Void> promise = Promise.promise();
        RequestOptions opts = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setFollowRedirects(false)
                .setAbsoluteURI(url)
                .setConnectTimeout(provider.timeoutMs())
                .setIdleTimeout(provider.timeoutMs())
                .setHeaders(GwHttpSupport.forwardRequestContext(ctx, contentHeaders(provider, url)));
        client.request(opts).onFailure(promise::tryFail).onSuccess(req -> {
            req.exceptionHandler(promise::tryFail)
                    .send()
                    .onFailure(promise::tryFail)
                    .onSuccess((HttpClientResponse resp) -> {
                        if (resp.statusCode() >= 400) {
                            ctx.response().setStatusCode(resp.statusCode() == 404 ? 404 : 502).end();
                            promise.tryComplete();
                            return;
                        }
                        HttpServerResponse out = ctx.response();
                        out.setStatusCode(200);
                        String mime = resp.getHeader("Content-Type");
                        if (mime != null && !mime.isBlank()) out.putHeader("Content-Type", mime);
                        String len = resp.getHeader("Content-Length");
                        if (len != null && !len.isBlank()) out.putHeader("Content-Length", len);
                        else out.setChunked(true);
                        out.putHeader("Cache-Control", "private, no-store");
                        resp.pipeTo(out).onComplete(promise);
                    });
        });
        return promise.future();
    }

    Future<Integer> cleanupExpired(Pool pool) {
        return pool.preparedQuery("""
                SELECT id, job_id, content_path FROM gw_media_job
                WHERE content_path IS NOT NULL AND content_expires_at IS NOT NULL
                  AND content_expires_at <= UTC_TIMESTAMP(3)
                LIMIT 100
                """).execute().compose(rows -> {
            Future<Integer> chain = Future.succeededFuture(0);
            for (Row row : rows) {
                long id = row.getLong("id");
                String pathStr = row.getString("content_path");
                chain = chain.compose(count -> localStorage.deleteQuietly(pathStr)
                        .compose(ignored -> pool.preparedQuery(
                                "UPDATE gw_media_job SET content_path=NULL, content_size_bytes=NULL, updated_at=UTC_TIMESTAMP(3) WHERE id=?")
                                .execute(Tuple.of(id)).map(count + 1)));
            }
            return chain;
        });
    }

    static String resolveContentUrl(Protocol protocol, Provider provider, String upstreamTaskId, String upstreamContentUrl) {
        if (upstreamContentUrl != null && !upstreamContentUrl.isBlank()) {
            if (upstreamContentUrl.startsWith("http://") || upstreamContentUrl.startsWith("https://")) {
                return upstreamContentUrl;
            }
            String rel = upstreamContentUrl.startsWith("/") ? upstreamContentUrl : "/" + upstreamContentUrl;
            return provider.baseUrl() + rel;
        }
        if (protocol == Protocol.OPENAI && upstreamTaskId != null && !upstreamTaskId.isBlank()) {
            return provider.baseUrl() + "/v1/videos/" + upstreamTaskId + "/content";
        }
        return null;
    }

    private static MultiMap contentHeaders(Provider provider, String url) {
        URI origin = URI.create(provider.baseUrl());
        URI content = URI.create(url);
        if (origin.getScheme().equalsIgnoreCase(content.getScheme())
                && origin.getHost().equalsIgnoreCase(content.getHost())
                && effectivePort(origin) == effectivePort(content)) {
            return GwMediaJobSupport.upstreamAuthHeaders(provider);
        }
        return MultiMap.caseInsensitiveMultiMap();
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String extensionForMime(String mime) {
        String lower = mime.toLowerCase();
        if (lower.contains("mp4")) return ".mp4";
        if (lower.contains("webm")) return ".webm";
        if (lower.contains("png")) return ".png";
        if (lower.contains("jpeg") || lower.contains("jpg")) return ".jpg";
        if (lower.contains("webp")) return ".webp";
        return ".bin";
    }
}
