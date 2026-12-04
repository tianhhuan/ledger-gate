package io.adminplatform.testkit.openapi;

import io.adminplatform.http.Contract;
import io.vertx.core.json.JsonObject;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;
import static org.junit.jupiter.api.Assertions.*;

final class OpenApiToolTest {
    private static final String MALL_EXTENSION_YAML = """
            openapi: 3.1.0
            info:
              title: Mall Extension
              version: 1.0.0
            tags:
              - name: Mall
                description: Mall module endpoints
            paths:
              /api/v1/extensions/mall/orders:
                post:
                  tags:
                    - Mall
                  summary: Create mall order
                  description: Creates a new mall order
                  operationId: mallCreateOrder
                  x-extension: true
                  x-permission: mall:order:create
                  security:
                    - MallBearerAuth: []
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          $ref: '#/components/schemas/MallOrderCreate'
                  responses:
                    '201':
                      description: Created
                      content:
                        application/json:
                          schema:
                            $ref: '#/components/schemas/MallOrderView'
            components:
              securitySchemes:
                MallBearerAuth:
                  type: http
                  scheme: bearer
              schemas:
                Id:
                  type: string
                  maxLength: 20
                  pattern: ^[1-9][0-9]{0,19}$
                MallOrderCreate:
                  type: object
                  additionalProperties: false
                  required:
                    - productId
                  properties:
                    productId:
                      $ref: '#/components/schemas/Id'
                    description:
                      type: string
                MallOrderView:
                  type: object
                  additionalProperties: false
                  required:
                    - id
                  properties:
                    id:
                      $ref: '#/components/schemas/Id'
            """;

    @Test
    void convertsExtensionYamlToContractJsonAndLoadsWithContract(@TempDir Path tempDir) throws Exception {
        Path extYaml = tempDir.resolve("mall.yaml");
        Files.writeString(extYaml, MALL_EXTENSION_YAML);
        Path contractRoot = tempDir.resolve("classes");
        Path outputJson = contractRoot.resolve("META-INF/contracts/mall.json");

        OpenApiTool.main(new String[]{"yaml-to-json", extYaml.toString(), outputJson.toString()});
        assertTrue(Files.isRegularFile(outputJson));

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{contractRoot.toUri().toURL()}, previous)) {
            Thread.currentThread().setContextClassLoader(loader);
            Contract contract = Contract.load(List.of("META-INF/contracts/mall.json"));
            Contract.Operation op = contract.operations().stream()
                    .filter(item -> "mallCreateOrder".equals(item.id()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("MallBearerAuth", op.securityScheme());
            assertTrue(op.extension());
            assertEquals("mall:order:create", op.permission());
            assertEquals("#/components/schemas/MallOrderCreate", op.schema());
            JsonObject orderCreateSchema = contract.specification()
                    .getJsonObject("components")
                    .getJsonObject("schemas")
                    .getJsonObject("MallOrderCreate");
            assertEquals("string", orderCreateSchema.getJsonObject("properties")
                    .getJsonObject("description").getString("type"));
            assertDoesNotThrow(() -> contract.validateResponse(op, new JsonObject().put("id", "9001")));
            assertThrows(RuntimeException.class, () -> contract.validateResponse(op, new JsonObject().put("id", "0")));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void mergesClasspathBaseYamlWithExtensionAndFailsFastOnConflicts(@TempDir Path tempDir) throws Exception {
        Path extYaml = tempDir.resolve("mall-merge.yaml");
        // Omit Id re-declaration here because base openapi.yaml includes description/examples on Id.
        String mergeableExt = MALL_EXTENSION_YAML.replace("""
                    Id:
                      type: string
                      maxLength: 20
                      pattern: ^[1-9][0-9]{0,19}$
                """, "");
        Files.writeString(extYaml, mergeableExt);

        Path mergedYaml = tempDir.resolve("merged-openapi.yaml");
        OpenApiTool.main(new String[]{"merge-yaml", mergedYaml.toString(), "--base-classpath", extYaml.toString()});
        assertTrue(Files.isRegularFile(mergedYaml));

        Map<String, Object> merged = new Yaml().load(Files.readString(mergedYaml));
        Map<String, Object> paths = (Map<String, Object>) merged.get("paths");
        assertTrue(paths.containsKey("/api/v1/auth/login"));
        assertTrue(paths.containsKey("/api/v1/extensions/mall/orders"));
        Map<String, Object> components = (Map<String, Object>) merged.get("components");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        assertTrue(schemas.containsKey("Id"));
        assertTrue(schemas.containsKey("MallOrderCreate"));

        // Duplicate operationId fails fast
        Path dupOpYaml = tempDir.resolve("dup-op.yaml");
        Files.writeString(dupOpYaml, """
                paths:
                  /api/v1/extensions/mall/ping:
                    get:
                      operationId: liveness
                      responses:
                        '200':
                          description: ok
                """);
        IllegalStateException dupOpError = assertThrows(IllegalStateException.class,
                () -> OpenApiTool.mergeYamlFromClasspath(tempDir.resolve("out1.yaml"), List.of(dupOpYaml)));
        assertTrue(dupOpError.getMessage().contains("liveness"));

        // Duplicate path + method fails fast
        Path dupRouteYaml = tempDir.resolve("dup-route.yaml");
        Files.writeString(dupRouteYaml, """
                paths:
                  /health/live:
                    get:
                      operationId: mallCustomHealth
                      responses:
                        '200':
                          description: ok
                """);
        IllegalStateException dupRouteError = assertThrows(IllegalStateException.class,
                () -> OpenApiTool.mergeYamlFromClasspath(tempDir.resolve("out2.yaml"), List.of(dupRouteYaml)));
        assertTrue(dupRouteError.getMessage().contains("/health/live"));

        // Conflicting schema fails fast
        Path conflictSchemaYaml = tempDir.resolve("conflict-schema.yaml");
        Files.writeString(conflictSchemaYaml, """
                paths: {}
                components:
                  schemas:
                    Id:
                      type: integer
                """);
        IllegalStateException conflictError = assertThrows(IllegalStateException.class,
                () -> OpenApiTool.mergeYamlFromClasspath(tempDir.resolve("out3.yaml"), List.of(conflictSchemaYaml)));
        assertTrue(conflictError.getMessage().contains("components.schemas.Id"));
    }
}
