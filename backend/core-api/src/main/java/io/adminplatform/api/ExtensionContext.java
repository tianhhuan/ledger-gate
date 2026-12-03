package io.adminplatform.api;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Registry of shared services scoped to a single application startup. */
public final class ExtensionContext {
    private final Map<Class<?>, Object> services = new ConcurrentHashMap<>();

    private final Map<String, String> settings;

    public ExtensionContext() { this(Map.of()); }

    public ExtensionContext(Map<String, String> settings) { this.settings = Map.copyOf(settings); }

    public Optional<String> setting(String key) { return Optional.ofNullable(settings.get(key)); }

    public <T> void registerService(Class<T> type, T service) {
        Objects.requireNonNull(service, "service");
        if (services.putIfAbsent(type, type.cast(service)) != null) {
            throw new IllegalStateException("Extension service already registered: " + type.getName());
        }
    }

    public <T> Optional<T> getService(Class<T> type) {
        return Optional.ofNullable(type.cast(services.get(type)));
    }
}
