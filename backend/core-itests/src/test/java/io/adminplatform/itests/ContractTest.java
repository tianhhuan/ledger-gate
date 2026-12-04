package io.adminplatform.itests;

import io.adminplatform.http.Contract;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

final class ContractTest {
    private static final Pattern PERMISSION_PATTERN =
            Pattern.compile("^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$");

    @Test void bundledRoutingAndValidationMatchOpenApiAndSeed() throws Exception {
        Map<String, Object> yaml = new Yaml().load(Files.readString(root().resolve("contracts/openapi.yaml")));
        var contract = new Contract();
        var snapshot = new JsonObject();
        for (String section : List.of("paths", "components")) snapshot.put(section, prune(yaml.get(section)));
        JsonObject paths = snapshot.getJsonObject("paths");
        var gatewayPermissions = paths.fieldNames().stream().filter(path -> path.startsWith("/api/v1/gw/"))
                .flatMap(path -> paths.getJsonObject(path).stream())
                .map(method -> ((JsonObject) method.getValue()).getString("x-permission")).collect(Collectors.toSet());
        var seededGatewayPermissions = seedCodes("V006__ai_gateway_admin_seed.sql", "gw");
        seededGatewayPermissions.addAll(seedCodes("V008__ai_gateway_v1_3.sql", "gw"));
        seededGatewayPermissions.addAll(seedCodes("V009__ai_gateway_v1_4_finops.sql", "gw"));
        assertEquals(seededGatewayPermissions, gatewayPermissions);
        assertEquals(40, gatewayPermissions.size());
        assertEquals(160, paths.stream().mapToInt(path -> ((JsonObject) path.getValue()).size()).sum());
        paths.fieldNames().removeIf(path -> path.startsWith("/api/v1/extensions/"));
        assertEquals(snapshot, contract.specification());
        assertEquals(159, contract.operations().size());
        assertEquals(159, contract.operations().stream().map(Contract.Operation::id).distinct().count());

        JsonObject permissionSchema = snapshot.getJsonObject("components").getJsonObject("schemas").getJsonObject("Permission");
        assertEquals(PERMISSION_PATTERN.pattern(), permissionSchema.getString("pattern"));
        assertEquals(128, permissionSchema.getInteger("maxLength"));
        for (Contract.Operation op : contract.operations()) {
            if (op.permission() != null) {
                assertTrue(op.permission().length() <= 128, "Permission exceeds 128 chars: " + op.permission());
                assertTrue(PERMISSION_PATTERN.matcher(op.permission()).matches(),
                        "Invalid permission format: " + op.permission());
            }
        }

        assertPermissions(contract, false, "sys", 35, seedCodes("V002__seed_core.sql", "sys"));
        var ledgerPermissions = seedCodes("V004__ledger_admin_seed.sql", "ledger");
        ledgerPermissions.addAll(seedCodes("V011__ledger_v1_6.sql", "ledger"));
        assertPermissions(contract, true, "ledger", 15, ledgerPermissions);
        assertEquals(gatewayPermissions, contract.operations().stream().filter(Contract.Operation::extension)
                .map(Contract.Operation::permission).filter(p -> p != null && p.startsWith("gw:")).collect(Collectors.toSet()));
        assertEquals(92, contract.operations().stream().filter(Contract.Operation::extension).count());
    }

    @Test void distinguishesExplicitBearerAuthFromSseTicketAuth() {
        var operations = new Contract().operations().stream().collect(Collectors.toMap(Contract.Operation::id, op -> op));
        var modules = operations.get("listSystemModules");
        assertFalse(modules.publicRoute());
        assertFalse(modules.stream());
        assertTrue(operations.get("streamMonitorEvents").stream());
        assertTrue(operations.get("gwStreamTraffic").stream());
    }

    @Test void ledgerV16AmountsAreDecimalStrings() {
        var schemas = new Contract().specification().getJsonObject("components").getJsonObject("schemas");
        var amounts = Map.of(
                "LedgerPostingRulePreviewRequest", List.of("amount"),
                "LedgerPostingRuleExecuteRequest", List.of("amount"),
                "LedgerPostingRulePreview", List.of("amount", "totalDebit", "totalCredit"),
                "LedgerPostingRulePreviewEntry", List.of("amount"),
                "LedgerTrialBalanceAssetTotal", List.of("openingDebitNormal", "openingCreditNormal",
                        "periodDebit", "periodCredit", "closingDebitNormal", "closingCreditNormal"),
                "LedgerTrialBalanceItem", List.of("openingBalance", "periodDebit", "periodCredit", "closingBalance"));
        amounts.forEach((schema, fields) -> {
            var properties = schemas.getJsonObject(schema).getJsonObject("properties");
            for (String field : fields) {
                var value = properties.getJsonObject(field);
                String reference = value.getString("$ref");
                if (reference != null) value = schemas.getJsonObject(reference.substring(reference.lastIndexOf('/') + 1));
                String pattern = field.equals("amount") ? "^[1-9][0-9]*$" : "^-?[0-9]+$";
                assertEquals("string", value.getString("type"), schema + "." + field);
                assertEquals(pattern, value.getString("pattern"), schema + "." + field);
            }
        });
    }

    private static void assertPermissions(Contract contract, boolean extension, String namespace, int count,
                                          Set<String> codes) throws Exception {
        Set<String> routes = contract.operations().stream().filter(op -> op.extension() == extension)
                .filter(op -> op.permission() == null || op.permission().startsWith(namespace + ":")).map(Contract.Operation::permission)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        assertEquals(count, codes.size());
        assertEquals(codes, routes);
        if (extension) {
            String ui = Files.readString(root().resolve("frontend/src/views/ledger/shared.ts"));
            var uiCodes = Pattern.compile("'(ledger:[a-z0-9-]+:[a-z0-9-]+)'").matcher(ui).results()
                    .map(match -> match.group(1)).collect(Collectors.toSet());
            assertEquals(codes, uiCodes);
        }
    }

    private static Set<String> seedCodes(String migration, String namespace) throws Exception {
        var seed = Files.readString(root().resolve("db/migrations").resolve(migration));
        return Pattern.compile("'(" + namespace + ":[a-z0-9-]+:[a-z0-9-]+)'").matcher(seed).results()
                .map(match -> match.group(1)).collect(Collectors.toSet());
    }

    static Path root() {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("contracts/openapi.yaml"))) root = root.getParent();
        if (root == null) throw new IllegalStateException("Could not locate repository");
        return root;
    }

    private static Object prune(Object value) {
        if (value instanceof List<?> values) return values.stream().map(ContractTest::prune).toList();
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> {
                String name = key.toString();
                if (item instanceof Map<?, ?> || !Set.of("description", "summary", "tags", "examples").contains(name)) result.put(name, prune(item));
            });
            return result;
        }
        return value;
    }
}
