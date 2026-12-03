package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalUsage;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class GwUsageNormalizer {
    static final Set<String> COUNTERS = Set.of("prompt_tokens", "completion_tokens", "total_tokens",
            "input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens",
            "promptTokenCount", "candidatesTokenCount", "thoughtsTokenCount", "cachedContentTokenCount");
    static final String PROMPT_DETAILS = "prompt_tokens_details";
    static final String COMPLETION_DETAILS = "completion_tokens_details";
    static final String INPUT_DETAILS = "input_tokens_details";
    static final String OUTPUT_DETAILS = "output_tokens_details";

    private GwUsageNormalizer() {}

    static CanonicalUsage decode(Protocol protocol, JsonObject usage) {
        return decode(protocol, usage, CanonicalUsage.ZERO);
    }

    static CanonicalUsage decode(Protocol protocol, JsonObject usage, CanonicalUsage previous) {
        if (usage == null || !hasCounters(protocol, usage)) return null;
        return switch (protocol) {
            case OPENAI -> openAi(usage);
            case GEMINI -> {
                long cacheRead = count(usage, "cachedContentTokenCount", 0);
                yield new CanonicalUsage(Math.max(0, count(usage, "promptTokenCount", 0) - cacheRead),
                        count(usage, "candidatesTokenCount", 0), count(usage, "thoughtsTokenCount", 0), cacheRead, 0);
            }
            case ANTHROPIC -> new CanonicalUsage(count(usage, "input_tokens", previous.inputTokens()),
                    count(usage, "output_tokens", previous.outputTokens()), 0,
                    count(usage, "cache_read_input_tokens", previous.cacheReadTokens()),
                    count(usage, "cache_creation_input_tokens", previous.cacheWriteTokens()));
        };
    }

    private static boolean hasCounters(Protocol protocol, JsonObject usage) {
        for (var entry : usage) {
            if (COUNTERS.contains(entry.getKey()) && entry.getValue() instanceof Number) return true;
        }
        return protocol == Protocol.OPENAI
                && (detail(usage, PROMPT_DETAILS, "cached_tokens", -1) >= 0
                || detail(usage, COMPLETION_DETAILS, "reasoning_tokens", -1) >= 0
                || detail(usage, INPUT_DETAILS, "cached_tokens", -1) >= 0
                || detail(usage, OUTPUT_DETAILS, "reasoning_tokens", -1) >= 0);
    }

    private static CanonicalUsage openAi(JsonObject usage) {
        boolean responsesShape = usage.getValue("input_tokens") instanceof Number
                || usage.getValue("output_tokens") instanceof Number
                || usage.getValue(INPUT_DETAILS) instanceof JsonObject
                || usage.getValue(OUTPUT_DETAILS) instanceof JsonObject;
        long prompt = responsesShape
                ? count(usage, "input_tokens", count(usage, "prompt_tokens", 0))
                : count(usage, "prompt_tokens", 0);
        long completion = responsesShape
                ? count(usage, "output_tokens", count(usage, "completion_tokens", 0))
                : count(usage, "completion_tokens", 0);
        long cacheRead = detail(usage, PROMPT_DETAILS, "cached_tokens", -1);
        if (cacheRead < 0) cacheRead = detail(usage, INPUT_DETAILS, "cached_tokens", 0);
        long reasoning = detail(usage, COMPLETION_DETAILS, "reasoning_tokens", -1);
        if (reasoning < 0) reasoning = detail(usage, OUTPUT_DETAILS, "reasoning_tokens", 0);
        long total = count(usage, "total_tokens", 0);
        // Grok can report reasoning separately from completion. Subtract to avoid overflow.
        boolean separateReasoning = reasoning > 0 && total >= prompt && total - prompt - completion >= reasoning;
        long output = separateReasoning ? completion : Math.max(0, completion - reasoning);
        return new CanonicalUsage(Math.max(0, prompt - cacheRead), output, reasoning, cacheRead, 0);
    }

    private static long detail(JsonObject usage, String field, String counter, long fallback) {
        return usage.getValue(field) instanceof JsonObject details ? count(details, counter, fallback) : fallback;
    }

    private static long count(JsonObject usage, String field, long fallback) {
        return usage.getValue(field) instanceof Number value ? Math.max(0, value.longValue()) : fallback;
    }
}
