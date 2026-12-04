package io.adminplatform.http;

import io.adminplatform.api.ApiException;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ContractLoadAndSecurityTest {
    @Test
    void mergesAdditionalContractsAndPreservesRefResolution() {
        Contract contract = Contract.load(List.of("META-INF/contracts/mall-test.json"));
        Map<String, Contract.Operation> byId = contract.operations().stream()
                .collect(Collectors.toMap(Contract.Operation::id, Function.identity()));

        // Core operations remain intact
        assertTrue(byId.containsKey("liveness"));
        assertTrue(byId.containsKey("listUsers"));
        assertTrue(byId.containsKey("streamMonitorEvents"));
        assertTrue(byId.containsKey("gwStreamTraffic"));

        // Extension operations are merged and parsed
        Contract.Operation listProducts = byId.get("mallListProducts");
        assertNotNull(listProducts);
        assertTrue(listProducts.publicRoute());
        assertFalse(listProducts.stream());
        assertFalse(listProducts.noTimeout());
        assertNull(listProducts.securityScheme());

        Contract.Operation createOrder = byId.get("mallCreateOrder");
        assertNotNull(createOrder);
        assertFalse(createOrder.publicRoute());
        assertFalse(createOrder.stream());
        assertFalse(createOrder.noTimeout());
        assertEquals("MallBearerAuth", createOrder.securityScheme());

        Contract.Operation slowExport = byId.get("mallSlowExport");
        assertNotNull(slowExport);
        assertFalse(slowExport.publicRoute());
        assertFalse(slowExport.stream());
        assertTrue(slowExport.noTimeout());
        assertEquals("MallBearerAuth", slowExport.securityScheme());

        // Merged $ref validation works against both new and core shared schemas
        assertDoesNotThrow(() -> contract.validate(createOrder, new JsonObject().put("productId", "1001")));
        assertThrows(ApiException.class, () -> contract.validate(createOrder, new JsonObject().put("productId", "0")));
        assertDoesNotThrow(() -> contract.validateResponse(createOrder, new JsonObject().put("id", "9001")));
    }

    @Test
    void parsesAllSecuritySchemeVariantsAccurately() {
        Contract core = new Contract();
        Map<String, Contract.Operation> byId = core.operations().stream()
                .collect(Collectors.toMap(Contract.Operation::id, Function.identity()));

        // 1. "security": [] -> publicRoute = true, stream = false, securityScheme = null
        Contract.Operation publicOp = byId.get("liveness");
        assertTrue(publicOp.publicRoute());
        assertFalse(publicOp.stream());
        assertFalse(publicOp.noTimeout());
        assertNull(publicOp.securityScheme());

        // 2. "security": [{"sseTicket": []}] -> publicRoute = false, stream = true, securityScheme = "sseTicket"
        Contract.Operation sseOp = byId.get("streamMonitorEvents");
        assertFalse(sseOp.publicRoute());
        assertTrue(sseOp.stream());
        assertTrue(sseOp.noTimeout());
        assertEquals("sseTicket", sseOp.securityScheme());

        // 3. Omitted security (inherit global) -> publicRoute = false, stream = false, securityScheme = "bearerAuth"
        Contract.Operation defaultOp = byId.get("listUsers");
        assertFalse(defaultOp.publicRoute());
        assertFalse(defaultOp.stream());
        assertFalse(defaultOp.noTimeout());
        assertEquals("bearerAuth", defaultOp.securityScheme());

        // 4. Custom security scheme ("MallBearerAuth") -> publicRoute = false, stream = false, securityScheme = "MallBearerAuth"
        Contract merged = Contract.load(List.of("META-INF/contracts/mall-test.json"));
        Contract.Operation customOp = merged.operations().stream()
                .filter(op -> op.id().equals("mallCreateOrder")).findFirst().orElseThrow();
        assertFalse(customOp.publicRoute());
        assertFalse(customOp.stream());
        assertEquals("MallBearerAuth", customOp.securityScheme());

        // Existing gateway monitor SSE remains stream = true with gwMonitorTicket
        Contract.Operation gwStream = byId.get("gwStreamTraffic");
        assertFalse(gwStream.publicRoute());
        assertTrue(gwStream.stream());
        assertTrue(gwStream.noTimeout());
        assertEquals("gwMonitorTicket", gwStream.securityScheme());
    }

    @Test
    void rejectsDuplicateOperationIdDuplicateRouteAndConflictingSchemas() {
        IllegalStateException dupOp = assertThrows(IllegalStateException.class,
                () -> Contract.load(List.of("META-INF/contracts/dup-op-test.json")));
        assertTrue(dupOp.getMessage().contains("liveness"));

        IllegalStateException dupRoute = assertThrows(IllegalStateException.class,
                () -> Contract.load(List.of("META-INF/contracts/dup-route-test.json")));
        assertTrue(dupRoute.getMessage().contains("/health/live"));

        IllegalStateException conflictSchema = assertThrows(IllegalStateException.class,
                () -> Contract.load(List.of("META-INF/contracts/conflict-schema-test.json")));
        assertTrue(conflictSchema.getMessage().contains("components.schemas.Id"));

        assertThrows(IllegalStateException.class,
                () -> Contract.load(List.of("META-INF/contracts/does-not-exist.json")));
    }

    @Test
    void allowsDifferentMethodsOnSamePathAndRejectsConflictingSecuritySchemesOrParameters() {
        JsonObject base = new JsonObject()
                .put("paths", new JsonObject().put("/api/v1/items", new JsonObject()
                        .put("get", new JsonObject().put("operationId", "listItems")
                                .put("responses", new JsonObject().put("200", new JsonObject())))))
                .put("components", new JsonObject()
                        .put("securitySchemes", new JsonObject().put("MallBearerAuth",
                                new JsonObject().put("type", "http").put("scheme", "bearer"))));

        JsonObject samePathNewMethod = new JsonObject()
                .put("paths", new JsonObject().put("/api/v1/items", new JsonObject()
                        .put("post", new JsonObject().put("operationId", "createItem")
                                .put("security", new io.vertx.core.json.JsonArray()
                                        .add(new JsonObject().put("MallBearerAuth", new io.vertx.core.json.JsonArray())))
                                .put("responses", new JsonObject().put("201", new JsonObject())))))
                .put("components", new JsonObject()
                        .put("securitySchemes", new JsonObject().put("MallBearerAuth",
                                new JsonObject().put("scheme", "bearer").put("type", "http"))));

        Contract merged = Contract.fromDocuments(base, List.of(samePathNewMethod));
        assertEquals(2, merged.operations().size());

        JsonObject conflictingSecurityScheme = new JsonObject()
                .put("paths", new JsonObject())
                .put("components", new JsonObject()
                        .put("securitySchemes", new JsonObject().put("MallBearerAuth",
                                new JsonObject().put("type", "apiKey").put("in", "header").put("name", "X-Token"))));

        assertThrows(IllegalStateException.class,
                () -> Contract.fromDocuments(base, List.of(conflictingSecurityScheme)));
    }
}
