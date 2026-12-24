package io.adminplatform.infra;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

public final class RedisScript {
    private final String name;
    private final String source;
    private final String sha1;

    private RedisScript(String name, String source) {
        this.name = Objects.requireNonNull(name, "name");
        this.source = Objects.requireNonNull(source, "source");
        if (source.isEmpty()) {
            throw new IllegalArgumentException("Redis Lua script must not be empty: " + name);
        }
        this.sha1 = sha1Hex(source);
    }

    public static RedisScript of(String name, String source) {
        return new RedisScript(name, source);
    }

    public static RedisScript fromResource(Class<?> anchor, String resourcePath) {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(resourcePath, "resourcePath");
        try (var stream = anchor.getResourceAsStream(resourcePath)) {
            if (stream == null) {
                throw new IllegalStateException("Missing Redis Lua script resource: " + resourcePath);
            }
            return new RedisScript(resourcePath, new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("Could not load Redis Lua script resource: " + resourcePath, failure);
        }
    }

    public String name() {
        return name;
    }

    public String source() {
        return source;
    }

    public String sha1() {
        return sha1;
    }

    public static String sha1Hex(String source) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(source.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-1 MessageDigest unavailable", impossible);
        }
    }
}
