package io.adminplatform.security;

import io.adminplatform.api.ApiException;
import io.adminplatform.infra.RedisScript;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

final class LoginGuards {
    private static final int CAPTCHA_TTL = 120;
    private static final RedisScript LIMIT = RedisScript.of("login-guards-limit", """
            local exceeded = 0
            for i, key in ipairs(KEYS) do
                local count = redis.call('INCR', key)
                if count == 1 then redis.call('EXPIRE', key, ARGV[1]) end
                if count > tonumber(ARGV[i+1]) then exceeded = 1 end
            end
            return exceeded
            """);
    private static final RedisScript CONSUME = RedisScript.of("login-guards-consume", """
            local value = redis.call('GET', KEYS[1])
            if not value then return 0 end
            redis.call('DEL', KEYS[1])
            if value == ARGV[1] then return 1 end
            return 0
            """);
    private final RedisStore redis;
    private final CryptoWorkers workers;

    LoginGuards(RedisStore redis, CryptoWorkers workers) {
        this.redis = redis;
        this.workers = workers;
    }

    Future<Void> limit(String bucket, String value, int max) {
        return limit(List.of("limit:" + bucket + ":" + Secrets.digest(value)), Integer.toString(max));
    }

    Future<Void> loginLimit(String ip, String username) {
        String normalized = java.text.Normalizer.normalize(username.toLowerCase(Locale.ROOT), java.text.Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "");
        return limit(List.of("limit:login-ip:" + Secrets.digest(ip), "limit:login-name:" + Secrets.digest(normalized)), "30", "10");
    }

    private Future<Void> limit(List<String> keys, String... limits) {
        var args = new String[limits.length + 1];
        args[0] = "60";
        System.arraycopy(limits, 0, args, 1, limits.length);
        return redis.eval(LIMIT, keys, args).map(value -> {
            if (value.toInteger() == 1) throw new ApiException(429, "TOO_MANY_REQUESTS", "Too many requests");
            return null;
        });
    }

    Future<JsonObject> captcha(boolean enabled, String ip) {
        if (!enabled) return Future.succeededFuture(new JsonObject().put("enabled", false)
                .put("captchaId", null).put("imageDataUrl", null).put("expiresIn", 0));
        String id = Secrets.random();
        String code = String.format(Locale.ROOT, "%06d", Secrets.RANDOM.nextInt(1_000_000));
        return limit("captcha", ip, 30).compose(ignored -> workers.submit(() -> render(code)))
                .compose(image -> redis.send(Command.SET, redis.key("captcha:" + id),
                                Secrets.digest(id + ":" + code), "EX", Integer.toString(CAPTCHA_TTL))
                        .map(result -> new JsonObject().put("enabled", true).put("captchaId", id)
                                .put("imageDataUrl", image).put("expiresIn", CAPTCHA_TTL)));
    }

    Future<Void> consume(String id, String code) {
        if (id == null) return Future.failedFuture(ApiException.invalid("captchaId", "Captcha ID and answer are required"));
        return redis.eval(CONSUME, List.of("captcha:" + id), Secrets.digest(id + ":" + code.strip())).map(value -> {
            if (value.toInteger() != 1) throw ApiException.unauthorized();
            return null;
        });
    }

    private static String render(String code) throws java.io.IOException {
        var image = new BufferedImage(172, 58, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(243, 246, 251));
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.setColor(new Color(174, 185, 205));
            for (int i = 0; i < 14; i++) graphics.drawLine(Secrets.RANDOM.nextInt(172), Secrets.RANDOM.nextInt(58),
                    Secrets.RANDOM.nextInt(172), Secrets.RANDOM.nextInt(58));
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setFont(new Font(Font.MONOSPACED, Font.BOLD, 31));
            for (int i = 0; i < code.length(); i++) {
                graphics.setColor(new Color(20 + Secrets.RANDOM.nextInt(65), 25, 72));
                graphics.drawString(code.substring(i, i + 1), 12 + i * 25, 36 + Secrets.RANDOM.nextInt(10));
            }
        } finally { graphics.dispose(); }
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(image, "png", buffer);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(buffer.toByteArray());
    }
}
