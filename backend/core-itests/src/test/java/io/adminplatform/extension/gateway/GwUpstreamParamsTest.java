package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class GwUpstreamParamsTest {
    private static Provider provider(Vendor vendor) {
        return new Provider(1L, Protocol.OPENAI, "https://openrouter.ai/api", "sk-test",
                Map.of(), true, false, 30000, true, List.of(), vendor);
    }

    private static Target target(Vendor vendor, JsonObject upstreamParams) {
        return new Target(10L, provider(vendor), "anthropic/claude-3.5-sonnet", 1, 100,
                GwPricingCalculator.routePrice("TOKEN", 0, 0, null, 0, 0, null), upstreamParams);
    }

    @Test
    void openrouterOverrideMergesProviderAndTransforms() {
        var params = new JsonObject().put("openrouter", new JsonObject()
                .put("mergePolicy", "OVERRIDE")
                .put("provider", new JsonObject()
                        .put("order", new JsonArray().add("Anthropic").add("Google"))
                        .put("allow_fallbacks", false))
                .put("transforms", new JsonArray().add("middle-out")));
        var payload = new JsonObject()
                .put("model", "anthropic/claude-3.5-sonnet")
                .put("provider", new JsonObject()
                        .put("order", new JsonArray().add("Azure"))
                        .put("data_collection", "deny"));

        GwUpstreamParams.apply(payload, target(Vendor.OPENROUTER, params));

        JsonObject outProvider = payload.getJsonObject("provider");
        assertEquals(List.of("Anthropic", "Google"), outProvider.getJsonArray("order").getList());
        assertFalse(outProvider.getBoolean("allow_fallbacks"));
        assertEquals("deny", outProvider.getString("data_collection"));
        assertEquals(List.of("middle-out"), payload.getJsonArray("transforms").getList());
    }

    @Test
    void openrouterDefaultIfAbsentPreservesClientValues() {
        var params = new JsonObject().put("openrouter", new JsonObject()
                .put("mergePolicy", "DEFAULT_IF_ABSENT")
                .put("provider", new JsonObject()
                        .put("order", new JsonArray().add("Anthropic"))
                        .put("zdr", true)));
        var payload = new JsonObject()
                .put("provider", new JsonObject().put("order", new JsonArray().add("Google")));

        GwUpstreamParams.apply(payload, target(Vendor.OPENROUTER, params));

        JsonObject outProvider = payload.getJsonObject("provider");
        assertEquals(List.of("Google"), outProvider.getJsonArray("order").getList());
        assertTrue(outProvider.getBoolean("zdr"));
    }

    @Test
    void standardProviderDropsOpenRouterParamsByDefault() {
        var params = new JsonObject().put("openrouter", new JsonObject()
                .put("provider", new JsonObject().put("only", new JsonArray().add("Anthropic"))));
        var payload = new JsonObject()
                .put("model", "gpt-4o")
                .put("provider", new JsonObject().put("only", new JsonArray().add("Azure")))
                .put("transforms", new JsonArray().add("middle-out"))
                .put("models", new JsonArray().add("openai/gpt-4o"))
                .put("route", "fallback")
                .put("temperature", 0.7);

        GwUpstreamParams.apply(payload, target(Vendor.STANDARD, params));

        assertFalse(payload.containsKey("provider"));
        assertFalse(payload.containsKey("transforms"));
        assertFalse(payload.containsKey("models"));
        assertFalse(payload.containsKey("route"));
        assertEquals(0.7, payload.getDouble("temperature"));
    }

    @Test
    void standardProviderHonorsCustomDropClientParams() {
        var params = new JsonObject().put("dropClientParams", new JsonArray().add("provider"));
        var payload = new JsonObject()
                .put("provider", new JsonObject().put("only", new JsonArray().add("Azure")))
                .put("transforms", new JsonArray().add("middle-out"));

        GwUpstreamParams.apply(payload, target(Vendor.STANDARD, params));

        assertFalse(payload.containsKey("provider"));
        assertTrue(payload.containsKey("transforms"));
    }

    @Test
    void crossProtocolAdapterAppliesOpenRouterParams() {
        var params = new JsonObject().put("openrouter", new JsonObject()
                .put("provider", new JsonObject().put("only", new JsonArray().add("Anthropic"))));
        var request = new CanonicalChatRequest(
                "claude-sonnet",
                false,
                List.of(),
                List.of(new Message(Role.USER, List.of(new TextPart("hello")))),
                List.of(), null, null, null, null, null, null);
        var route = new Route(1L, "claude-sonnet", "Claude", RouteType.CHAT, 4096,
                GwPricingCalculator.routePrice("TOKEN", 0, 0, null, 0, 0, null));

        JsonObject encoded = OpenAiUpstreamAdapter.INSTANCE.encodeChatRequest(
                request, target(Vendor.OPENROUTER, params), route);
        assertEquals(List.of("Anthropic"), encoded.getJsonObject("provider").getJsonArray("only").getList());
    }
}
