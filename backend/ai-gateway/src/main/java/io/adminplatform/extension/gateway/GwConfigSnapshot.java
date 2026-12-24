package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;

record GwConfigSnapshot(YearMonth month, Map<String, Route> routes, Map<Long, List<Target>> targets,
                        Map<String, Key> keysByHash, Map<Long, DeptPolicy> policies, Map<Long, String> budgetLimits,
                        Map<String, Project> projects, Map<Long, Provider> providers, Map<String, Key> secondaryKeysByHash) {
    GwConfigSnapshot {
        projects = projects == null ? Map.of() : projects;
        providers = providers == null ? Map.of() : providers;
    }

    GwConfigSnapshot(YearMonth month, Map<String, Route> routes, Map<Long, List<Target>> targets,
                     Map<String, Key> keys, Map<Long, DeptPolicy> policies, Map<Long, String> budgetLimits,
                     Map<String, Project> projects, Map<Long, Provider> providers) {
        this(month, routes, targets, keys, policies, budgetLimits, projects, providers, Map.of());
    }

    GwConfigSnapshot(YearMonth month, Map<String, Route> routes, Map<Long, List<Target>> targets,
                     Map<String, Key> keys, Map<Long, DeptPolicy> policies, Map<Long, String> budgetLimits,
                     Map<String, Project> projects) {
        this(month, routes, targets, keys, policies, budgetLimits, projects, Map.of());
    }

    GwConfigSnapshot(YearMonth month, Map<String, Route> routes, Map<Long, List<Target>> targets,
                     Map<String, Key> keys, Map<Long, DeptPolicy> policies, Map<Long, String> budgetLimits) {
        this(month, routes, targets, keys, policies, budgetLimits, Map.of(), Map.of());
    }
    enum Protocol { OPENAI, ANTHROPIC, GEMINI }
    enum Vendor {
        STANDARD, OPENROUTER;

        static Vendor from(String raw) {
            if (raw == null || raw.isBlank()) return STANDARD;
            return "OPENROUTER".equalsIgnoreCase(raw.trim()) ? OPENROUTER : STANDARD;
        }
    }
    enum RouteType { CHAT, EMBEDDING, IMAGE, VIDEO, AUDIO_STT, AUDIO_TTS }

    enum RoutingStrategy { PRIORITY_WEIGHT, LEAST_LATENCY, CACHE_AFFINITY }

    record ProviderKey(long id, String label, String apiKey, int priority, int weight) {
        @Override public String toString() { return "ProviderKey[id=" + id + "]"; }
    }

    record Provider(long id, Protocol protocol, String baseUrl, String apiKey, Map<String, String> headers,
                    boolean injectStreamUsage, boolean chargeOnSafetyBlock, int timeoutMs,
                    boolean supportsResponsesApi, List<ProviderKey> keys, Vendor vendor) {
        Provider {
            vendor = vendor == null ? Vendor.STANDARD : vendor;
        }

        Provider(long id, Protocol protocol, String baseUrl, String apiKey, Map<String, String> headers,
                 boolean injectStreamUsage, boolean chargeOnSafetyBlock, int timeoutMs,
                 boolean supportsResponsesApi, List<ProviderKey> keys) {
            this(id, protocol, baseUrl, apiKey, headers, injectStreamUsage, chargeOnSafetyBlock, timeoutMs,
                    supportsResponsesApi, keys, Vendor.STANDARD);
        }

        Provider(long id, Protocol protocol, String baseUrl, String apiKey, Map<String, String> headers,
                 boolean injectStreamUsage, boolean chargeOnSafetyBlock, int timeoutMs) {
            this(id, protocol, baseUrl, apiKey, headers, injectStreamUsage, chargeOnSafetyBlock, timeoutMs,
                    true, List.of(new ProviderKey(-id, "Default", apiKey, 10, 100)), Vendor.STANDARD);
        }

        @Override public String toString() { return "Provider[id=" + id + ", protocol=" + protocol + "]"; }
    }

    record Route(long id, String model, String displayName, RouteType type, int defaultMaxTokens,
                 GwPricingCalculator.Price price, RoutingStrategy routingStrategy, int stickyTtlSec,
                 String description, JsonObject capabilities, Integer contextWindow, Integer maxOutputTokens,
                 boolean catalogVisible) {
        Route(long id, String model, String displayName, RouteType type, int defaultMaxTokens,
              GwPricingCalculator.Price price) {
            this(id, model, displayName, type, defaultMaxTokens, price, RoutingStrategy.PRIORITY_WEIGHT,
                    0, null, null, null, null, true);
        }
    }

    record Target(long id, Provider provider, String model, int priority, int weight,
                  GwPricingCalculator.Price upstreamPrice, JsonObject upstreamParams) {
        Target(long id, Provider provider, String model, int priority, int weight,
               GwPricingCalculator.Price upstreamPrice) {
            this(id, provider, model, priority, weight, upstreamPrice, null);
        }
    }

    record Project(long id, String projectCode, long deptId, String status, Integer maxConcurrentRequests) {
        Project(long id, String projectCode, long deptId, String status) {
            this(id, projectCode, deptId, status, null);
        }
    }

    record Key(long id, long ownerId, long deptId, Set<String> allowedModels, String status, Instant expiresAt,
               Integer rpm, Integer tpm, Integer maxConcurrentJobs, Long monthlyQuota, Long totalQuota,
               String projectCode, boolean allowProjectOverride, Set<RouteType> allowedRouteTypes,
               List<GwCidr> allowedCidrs, Integer maxConcurrentRequests, String secondaryKeyHash,
               Instant secondaryKeyExpiresAt) {
        Key {
            projectCode = projectCode == null ? "" : projectCode;
            allowedRouteTypes = Set.copyOf(allowedRouteTypes);
            allowedCidrs = List.copyOf(allowedCidrs);
        }

        Key(long id, long ownerId, long deptId, Set<String> allowedModels, String status, Instant expiresAt,
            Integer rpm, Integer tpm, Integer maxConcurrentJobs, Long monthlyQuota, Long totalQuota,
            String projectCode, boolean allowProjectOverride) {
            this(id, ownerId, deptId, allowedModels, status, expiresAt, rpm, tpm, maxConcurrentJobs,
                    monthlyQuota, totalQuota, projectCode, allowProjectOverride, Set.of(), List.of(), null, null, null);
        }

        Key(long id, long ownerId, long deptId, Set<String> allowedModels, String status, Instant expiresAt,
            Integer rpm, Integer tpm, Integer maxConcurrentJobs, Long monthlyQuota, Long totalQuota) {
            this(id, ownerId, deptId, allowedModels, status, expiresAt, rpm, tpm, maxConcurrentJobs,
                    monthlyQuota, totalQuota, "", false);
        }

        boolean allows(String model) { return model != null && (allowedModels.isEmpty() || allowedModels.contains(model)); }
    }

    record DeptPolicy(long monthlyBaseBudget, int warningThreshold, GwKeyTemplates selfKeyTemplate) {}
}
