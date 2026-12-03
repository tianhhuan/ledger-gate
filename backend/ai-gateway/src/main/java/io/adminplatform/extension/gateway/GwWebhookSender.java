package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.codec.BodyCodec;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class GwWebhookSender {
    private static final int IV_BYTES = 12;
    private static final int MAX_ERROR_LEN = 500;
    private static final int MAX_MASKED_LEN = 255;

    private final Vertx vertx;
    private final WebClient web;
    private final boolean allowPrivate;
    private final long timeoutMs;

    GwWebhookSender(Vertx vertx, WebClient web, boolean allowPrivate, long timeoutMs) {
        this.vertx = vertx;
        this.web = web;
        this.allowPrivate = allowPrivate;
        this.timeoutMs = timeoutMs;
    }

    record DeliveryResult(boolean delivered, Integer httpStatus, int latencyMs, String errorMessage) {
        JsonObject toTestResultJson() {
            return new JsonObject()
                    .put("delivered", delivered)
                    .put("httpStatus", httpStatus)
                    .put("latencyMs", latencyMs)
                    .put("errorMessage", errorMessage);
        }
    }

    Future<URI> validateTargetUrl(String rawUrl) {
        URI uri;
        try {
            uri = parseAndValidateSyntax(rawUrl);
        } catch (ApiException invalid) {
            return Future.failedFuture(invalid);
        }
        String host = stripIpv6Brackets(uri.getHost());
        return vertx.executeBlocking(() -> {
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException failure) {
                throw ApiException.invalid("webhookUrl", "Webhook host could not be resolved");
            }
            if (addresses == null || addresses.length == 0) {
                throw ApiException.invalid("webhookUrl", "Webhook host could not be resolved");
            }
            if (!allowPrivate) {
                for (InetAddress address : addresses) {
                    if (isDisallowedAddress(address)) {
                        throw ApiException.invalid("webhookUrl",
                                "Webhook target IP address is blocked by SSRF protection");
                    }
                }
            }
            return uri;
        }, false);
    }

    Future<DeliveryResult> send(String targetUrl, String secret, String eventType, JsonObject payload) {
        long startNanos = System.nanoTime();
        String rawBody = payload.encode();
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        return validateTargetUrl(targetUrl).compose(uri -> {
            var request = web.postAbs(uri.toASCIIString())
                    .followRedirects(false)
                    .timeout(timeoutMs)
                    .as(BodyCodec.none())
                    .putHeader("Content-Type", "application/json")
                    .putHeader("X-GW-Alert-Event", eventType)
                    .putHeader("X-GW-Timestamp", timestamp);
            if (secret != null && !secret.isEmpty()) {
                request.putHeader("X-GW-Signature", sign(secret, timestamp, rawBody));
            }
            return request.sendBuffer(Buffer.buffer(rawBody.getBytes(StandardCharsets.UTF_8))).map(response -> {
                int latencyMs = elapsedMs(startNanos);
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return new DeliveryResult(true, status, latencyMs, null);
                }
                return new DeliveryResult(false, status, latencyMs,
                        truncate("Webhook returned HTTP " + status, MAX_ERROR_LEN));
            });
        }).recover(failure -> Future.succeededFuture(new DeliveryResult(
                false, null, elapsedMs(startNanos), safeErrorMessage(failure))));
    }

    static String maskUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        try {
            URI uri = new URI(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) return "****";
            StringBuilder masked = new StringBuilder();
            masked.append(scheme.toLowerCase(Locale.ROOT)).append("://").append(host);
            if (uri.getPort() != -1) {
                masked.append(':').append(uri.getPort());
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty()) {
                String withoutLeading = path.startsWith("/") ? path.substring(1) : path;
                if (!withoutLeading.isEmpty()) {
                    int nextSlash = withoutLeading.indexOf('/');
                    if (nextSlash < 0) {
                        masked.append('/').append(withoutLeading);
                    } else {
                        masked.append('/').append(withoutLeading, 0, nextSlash).append("/****");
                    }
                }
            }
            return truncate(masked.toString(), MAX_MASKED_LEN);
        } catch (URISyntaxException ignored) {
            return "****";
        }
    }

    static String sign(String secret, String timestampSeconds, String rawJsonBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((timestampSeconds + "." + rawJsonBody).getBytes(StandardCharsets.UTF_8));
            return "sha256=" + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not compute webhook HMAC signature", failure);
        }
    }

    static Buffer encryptPacked(GwCryptoService crypto, String plaintext, String field, int maxBytes) {
        GwCryptoService.Encrypted encrypted = crypto.encrypt(plaintext);
        byte[] iv = Base64.getDecoder().decode(encrypted.iv());
        byte[] cipher = Base64.getDecoder().decode(encrypted.ciphertext());
        if (iv.length != IV_BYTES) {
            throw new IllegalStateException("Unexpected encryption IV length");
        }
        if (iv.length + cipher.length > maxBytes) {
            throw ApiException.invalid(field, field + " exceeds maximum encrypted storage length");
        }
        return Buffer.buffer(iv.length + cipher.length).appendBytes(iv).appendBytes(cipher);
    }

    static String decryptPacked(GwCryptoService crypto, Buffer packed) {
        if (packed == null || packed.length() <= IV_BYTES) {
            return null;
        }
        byte[] all = packed.getBytes();
        String iv = Base64.getEncoder().encodeToString(Arrays.copyOfRange(all, 0, IV_BYTES));
        String cipher = Base64.getEncoder().encodeToString(Arrays.copyOfRange(all, IV_BYTES, all.length));
        return crypto.decrypt(cipher, iv);
    }

    static URI parseAndValidateSyntax(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw ApiException.invalid("webhookUrl", "Webhook URL must not be blank");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException failure) {
            throw ApiException.invalid("webhookUrl", "Invalid webhook URL syntax");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw ApiException.invalid("webhookUrl", "Webhook URL scheme must be http or https");
        }
        if (uri.getRawUserInfo() != null
                || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
            throw ApiException.invalid("webhookUrl", "Webhook URL must not contain userinfo");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw ApiException.invalid("webhookUrl", "Webhook URL must contain a valid host");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw ApiException.invalid("webhookUrl", "Webhook URL port is out of range");
        }
        return uri;
    }

    static boolean isDisallowedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 0.0.0.0/8 ("this network")
            if (b0 == 0) return true;
            // RFC 1918 class A private range
            if (b0 == 10) return true;
            // 100.64.0.0/10 (RFC 6598 CGNAT)
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;
            // 127.0.0.0/8 (loopback)
            if (b0 == 127) return true;
            // 169.254.0.0/16 (link-local / cloud metadata)
            if (b0 == 169 && b1 == 254) return true;
            // RFC 1918 class B private range
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            // RFC 1918 class C private range
            if (b0 == 192 && b1 == 168) return true;
            return false;
        }
        if (bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // fc00::/7 (IPv6 ULA)
            if ((b0 & 0xFE) == 0xFC) return true;
            // fe80::/10 (IPv6 link-local)
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return true;
            // IPv4-mapped (::ffff:a.b.c.d) or IPv4-compatible (::a.b.c.d)
            if (isAllZero(bytes, 0, 10)
                    && ((bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF)
                    || (bytes[10] == 0 && bytes[11] == 0))) {
                try {
                    return isDisallowedAddress(InetAddress.getByAddress(Arrays.copyOfRange(bytes, 12, 16)));
                } catch (UnknownHostException ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAllZero(byte[] bytes, int from, int toExclusive) {
        for (int i = from; i < toExclusive; i++) {
            if (bytes[i] != 0) return false;
        }
        return true;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static int elapsedMs(long startNanos) {
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, ms));
    }

    private static String safeErrorMessage(Throwable failure) {
        if (failure instanceof ApiException api) {
            return truncate(api.getMessage(), MAX_ERROR_LEN);
        }
        // Never include raw exception messages from HTTP clients, which can leak target URLs.
        String simple = failure == null ? "UnknownError" : failure.getClass().getSimpleName();
        if (simple.contains("Timeout")) {
            return "Webhook delivery timed out";
        }
        return truncate("Webhook delivery failed (" + simple + ")", MAX_ERROR_LEN);
    }

    static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) return value;
        return value.substring(0, maxLen);
    }
}
