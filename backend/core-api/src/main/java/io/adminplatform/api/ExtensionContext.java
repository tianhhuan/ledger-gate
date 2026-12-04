package io.adminplatform.api;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Registry of shared services scoped to a single application startup. */
public final class ExtensionContext {
    private final Map<Class<?>, Object> services = new ConcurrentHashMap<>();
    private final Map<String, RealmAuthenticator> authenticators = new ConcurrentHashMap<>();
    private final Map<String, OutboxHandler> outboxHandlers = new ConcurrentHashMap<>();

    private final Map<String, String> settings;

    public ExtensionContext() { this(Map.of()); }

    public ExtensionContext(Map<String, String> settings) { this.settings = Map.copyOf(settings); }

    public Optional<String> setting(String key) { return Optional.ofNullable(settings.get(key)); }

    public <T> void registerService(Class<T> type, T service) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(service, "service");
        if (services.putIfAbsent(type, type.cast(service)) != null) {
            throw new IllegalStateException("Extension service already registered: " + type.getName());
        }
    }

    /** Registers an exclusive service/strategy instance, failing fast if one is already registered. */
    public <T> void registerExclusiveService(Class<T> type, T instance) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(instance, "instance");
        if (services.putIfAbsent(type, type.cast(instance)) != null) {
            throw new IllegalStateException("Exclusive extension service already registered: " + type.getName());
        }
    }

    public <T> Optional<T> getService(Class<T> type) {
        return Optional.ofNullable(type.cast(services.get(type)));
    }

    /** Resolves a required service or fails fast when the dependency is absent. */
    public <T> T requireService(Class<T> type) {
        Objects.requireNonNull(type, "type");
        T service = type.cast(services.get(type));
        if (service == null) {
            throw new IllegalStateException("Required extension service is missing: " + type.getName());
        }
        return service;
    }

    /** Registers a realm authenticator uniquely keyed by {@link RealmAuthenticator#scheme()}. */
    public void registerAuthenticator(RealmAuthenticator authenticator) {
        Objects.requireNonNull(authenticator, "authenticator");
        String scheme = Objects.requireNonNull(authenticator.scheme(), "authenticator.scheme()");
        if (scheme.isBlank()) {
            throw new IllegalArgumentException("Authenticator scheme must not be blank");
        }
        if (authenticators.putIfAbsent(scheme, authenticator) != null) {
            throw new IllegalStateException("RealmAuthenticator already registered for scheme: " + scheme);
        }
    }

    public Optional<RealmAuthenticator> getAuthenticator(String scheme) {
        if (scheme == null) return Optional.empty();
        return Optional.ofNullable(authenticators.get(scheme));
    }

    public Map<String, RealmAuthenticator> authenticators() {
        return Map.copyOf(authenticators);
    }

    /** Registers an outbox handler uniquely keyed by topic, failing fast on duplicate topics. */
    public void registerOutboxHandler(String topic, OutboxHandler handler) {
        Objects.requireNonNull(topic, "topic");
        if (topic.isBlank() || topic.length() > 64) {
            throw new IllegalArgumentException("Outbox topic must contain 1 to 64 characters");
        }
        Objects.requireNonNull(handler, "handler");
        if (outboxHandlers.putIfAbsent(topic, handler) != null) {
            throw new IllegalStateException("OutboxHandler already registered for topic: " + topic);
        }
    }

    public Map<String, OutboxHandler> outboxHandlers() {
        return Map.copyOf(outboxHandlers);
    }
}
