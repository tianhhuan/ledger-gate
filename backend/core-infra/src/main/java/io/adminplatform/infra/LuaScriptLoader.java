package io.adminplatform.infra;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Loads UTF-8 Lua script files from classpath resources.
 */
public final class LuaScriptLoader {
    private LuaScriptLoader() {}

    public static String load(String resourcePath) {
        return load(LuaScriptLoader.class, resourcePath);
    }

    public static String load(Class<?> anchor, String resourcePath) {
        Objects.requireNonNull(anchor, "anchor");
        if (resourcePath == null || resourcePath.isBlank()) {
            throw new IllegalArgumentException("Lua script resource path must not be blank");
        }
        String normalized = resourcePath.startsWith("/") ? resourcePath : "/" + resourcePath;
        try (InputStream source = anchor.getResourceAsStream(normalized)) {
            if (source == null) {
                throw new IllegalStateException("Missing Lua script resource: " + normalized);
            }
            return new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not load Lua script resource: " + normalized, failure);
        }
    }
}
