package io.adminplatform.testkit.openapi;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.ObjectMapper;

/**
 * CLI and programmatic tool for converting extension OpenAPI YAML contracts to runtime JSON
 * and merging extension OpenAPI YAML files onto the base LedgerGate OpenAPI contract.
 */
public final class OpenApiTool {
    public static final String BASE_OPENAPI_RESOURCE = "META-INF/ledgergate/openapi/openapi.yaml";
    private static final Set<String> PRUNED_METADATA_KEYS = Set.of("description", "summary", "tags", "examples");
    private static final List<String> COMPONENT_SECTIONS = List.of("schemas", "parameters", "responses", "securitySchemes");
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private OpenApiTool() {}

    public static void main(String[] args) throws Exception {
        if (args == null || args.length == 0) {
            throw new IllegalArgumentException(usage());
        }
        switch (args[0]) {
            case "yaml-to-json" -> {
                if (args.length != 3) {
                    throw new IllegalArgumentException("Usage: yaml-to-json <inputYaml> <outputJson>");
                }
                yamlToJson(Path.of(args[1]), Path.of(args[2]));
            }
            case "merge-yaml" -> runMergeYamlCli(args);
            default -> throw new IllegalArgumentException("Unknown subcommand: " + args[0] + System.lineSeparator() + usage());
        }
    }

    private static void runMergeYamlCli(String[] args) throws IOException {
        boolean baseClasspath = false;
        Path basePath = null;
        var positional = new ArrayList<Path>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("--base-classpath".equals(arg)) {
                baseClasspath = true;
            } else if ("--base".equals(arg)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--base requires a file path");
                }
                basePath = Path.of(args[++i]);
            } else if (arg.startsWith("-")) {
                throw new IllegalArgumentException("Unknown option for merge-yaml: " + arg);
            } else {
                positional.add(Path.of(arg));
            }
        }
        if (baseClasspath && basePath != null) {
            throw new IllegalArgumentException("Cannot specify both --base-classpath and --base");
        }
        if (positional.size() < 2) {
            throw new IllegalArgumentException(
                    "Usage: merge-yaml <outputYaml> [--base-classpath] [--base <baseYaml>] <extYaml...>");
        }
        Path outputYaml = positional.getFirst();
        List<Path> extensions = positional.subList(1, positional.size());
        if (basePath != null) {
            mergeYaml(basePath, outputYaml, extensions);
        } else {
            mergeYamlFromClasspath(outputYaml, extensions);
        }
    }

    public static Path yamlToJson(Path inputYaml, Path outputJson) throws IOException {
        Objects.requireNonNull(inputYaml, "inputYaml");
        Objects.requireNonNull(outputJson, "outputJson");
        Map<String, Object> loaded = loadYamlFile(inputYaml);
        String json = toContractJson(loaded);
        writeParentAndFile(outputJson, json);
        return outputJson;
    }

    public static String toContractJson(Map<String, Object> document) throws IOException {
        Objects.requireNonNull(document, "document");
        var contractDoc = new LinkedHashMap<String, Object>();
        for (String section : List.of("paths", "components")) {
            Object value = document.get(section);
            if (value != null) {
                contractDoc.put(section, prune(value));
            }
        }
        return JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(contractDoc) + System.lineSeparator();
    }

    public static Path mergeYamlFromClasspath(Path outputYaml, List<Path> extensionYamls) throws IOException {
        Objects.requireNonNull(outputYaml, "outputYaml");
        Objects.requireNonNull(extensionYamls, "extensionYamls");
        Map<String, Object> base = loadYamlClasspath(BASE_OPENAPI_RESOURCE);
        return mergeAndWriteYaml(base, outputYaml, extensionYamls);
    }

    public static Path mergeYaml(Path baseYaml, Path outputYaml, List<Path> extensionYamls) throws IOException {
        Objects.requireNonNull(baseYaml, "baseYaml");
        Objects.requireNonNull(outputYaml, "outputYaml");
        Objects.requireNonNull(extensionYamls, "extensionYamls");
        Map<String, Object> base = loadYamlFile(baseYaml);
        return mergeAndWriteYaml(base, outputYaml, extensionYamls);
    }

    private static Path mergeAndWriteYaml(Map<String, Object> base, Path outputYaml, List<Path> extensionYamls) throws IOException {
        var additions = new ArrayList<Map<String, Object>>(extensionYamls.size());
        for (Path ext : extensionYamls) {
            additions.add(loadYamlFile(ext));
        }
        Map<String, Object> merged = mergeDocuments(base, additions);
        writeParentAndFile(outputYaml, dumpYaml(merged));
        return outputYaml;
    }

    public static Map<String, Object> mergeDocuments(Map<String, Object> base, List<Map<String, Object>> additions) {
        Objects.requireNonNull(base, "base");
        Map<String, Object> target = copyMap(base);
        Set<String> operationIds = collectOperationIds(target);
        if (additions != null) {
            for (Map<String, Object> addition : additions) {
                if (addition == null) continue;
                mergeTags(target, addition);
                mergePaths(target, addition, operationIds);
                mergeComponents(target, addition);
            }
        }
        return target;
    }

    private static void mergeTags(Map<String, Object> target, Map<String, Object> addition) {
        Object addTagsObj = addition.get("tags");
        if (!(addTagsObj instanceof List<?> addTags) || addTags.isEmpty()) return;
        List<Object> baseTags = target.get("tags") instanceof List<?> existing
                ? new ArrayList<>(copyList(existing))
                : new ArrayList<>();
        Set<String> existingNames = new HashSet<>();
        for (Object item : baseTags) {
            if (item instanceof Map<?, ?> tagMap && tagMap.get("name") != null) {
                existingNames.add(tagMap.get("name").toString());
            }
        }
        for (Object item : addTags) {
            if (item instanceof Map<?, ?> tagMap && tagMap.get("name") != null) {
                if (existingNames.add(tagMap.get("name").toString())) {
                    baseTags.add(copyValue(item));
                }
            } else {
                baseTags.add(copyValue(item));
            }
        }
        target.put("tags", baseTags);
    }

    private static Set<String> collectOperationIds(Map<String, Object> document) {
        var operationIds = new HashSet<String>();
        Object pathsObj = document.get("paths");
        if (!(pathsObj instanceof Map<?, ?> paths)) return operationIds;
        for (Object pathEntry : paths.values()) {
            if (!(pathEntry instanceof Map<?, ?> methods)) continue;
            for (Object opObj : methods.values()) {
                if (opObj instanceof Map<?, ?> opDef) {
                    Object id = opDef.get("operationId");
                    if (id != null && !operationIds.add(id.toString())) {
                        throw new IllegalStateException("Duplicate contract operationId: " + id);
                    }
                }
            }
        }
        return operationIds;
    }

    @SuppressWarnings("unchecked")
    private static void mergePaths(Map<String, Object> target, Map<String, Object> addition, Set<String> operationIds) {
        Object addPathsObj = addition.get("paths");
        if (addPathsObj == null) return;
        if (!(addPathsObj instanceof Map<?, ?> addPaths)) {
            throw new IllegalStateException("Invalid contract paths section");
        }
        Map<String, Object> basePaths;
        Object existingPathsObj = target.get("paths");
        if (existingPathsObj == null) {
            basePaths = new LinkedHashMap<>();
            target.put("paths", basePaths);
        } else if (existingPathsObj instanceof Map<?, ?>) {
            basePaths = (Map<String, Object>) existingPathsObj;
        } else {
            throw new IllegalStateException("Invalid base contract paths section");
        }

        for (Map.Entry<?, ?> pathEntry : addPaths.entrySet()) {
            String path = pathEntry.getKey().toString();
            if (!(pathEntry.getValue() instanceof Map<?, ?> addMethods)) {
                throw new IllegalStateException("Invalid contract paths entry for " + path);
            }
            Map<String, Object> baseMethods;
            Object existingMethodsObj = basePaths.get(path);
            if (existingMethodsObj == null) {
                baseMethods = new LinkedHashMap<>();
                basePaths.put(path, baseMethods);
            } else if (existingMethodsObj instanceof Map<?, ?>) {
                baseMethods = (Map<String, Object>) existingMethodsObj;
            } else {
                throw new IllegalStateException("Invalid base contract paths entry for " + path);
            }

            for (Map.Entry<?, ?> methodEntry : addMethods.entrySet()) {
                String method = methodEntry.getKey().toString();
                if (hasKeyIgnoreCase(baseMethods, method)) {
                    throw new IllegalStateException("Duplicate contract endpoint: "
                            + method.toUpperCase(Locale.ROOT) + " " + path);
                }
                if (!(methodEntry.getValue() instanceof Map<?, ?> opDef)) {
                    throw new IllegalStateException("Invalid contract operation for "
                            + method.toUpperCase(Locale.ROOT) + " " + path);
                }
                Object opIdObj = opDef.get("operationId");
                if (opIdObj != null) {
                    String opId = opIdObj.toString();
                    if (!operationIds.add(opId)) {
                        throw new IllegalStateException("Duplicate contract operationId: " + opId);
                    }
                }
                baseMethods.put(method, copyMap(opDef));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeComponents(Map<String, Object> target, Map<String, Object> addition) {
        Object addCompObj = addition.get("components");
        if (addCompObj == null) return;
        if (!(addCompObj instanceof Map<?, ?> addComponents)) {
            throw new IllegalStateException("Invalid contract components section");
        }
        Map<String, Object> baseComponents;
        Object existingCompObj = target.get("components");
        if (existingCompObj == null) {
            baseComponents = new LinkedHashMap<>();
            target.put("components", baseComponents);
        } else if (existingCompObj instanceof Map<?, ?>) {
            baseComponents = (Map<String, Object>) existingCompObj;
        } else {
            throw new IllegalStateException("Invalid base contract components section");
        }

        for (String section : COMPONENT_SECTIONS) {
            Object addSectionObj = addComponents.get(section);
            if (addSectionObj == null) continue;
            if (!(addSectionObj instanceof Map<?, ?> addSection)) {
                throw new IllegalStateException("Invalid contract components." + section + " section");
            }
            Map<String, Object> baseSection;
            Object existingSectionObj = baseComponents.get(section);
            if (existingSectionObj == null) {
                baseSection = new LinkedHashMap<>();
                baseComponents.put(section, baseSection);
            } else if (existingSectionObj instanceof Map<?, ?>) {
                baseSection = (Map<String, Object>) existingSectionObj;
            } else {
                throw new IllegalStateException("Invalid base contract components." + section + " section");
            }

            for (Map.Entry<?, ?> entry : addSection.entrySet()) {
                String key = entry.getKey().toString();
                Object incoming = entry.getValue();
                if (baseSection.containsKey(key)) {
                    Object existing = baseSection.get(key);
                    if (!deepEquals(existing, incoming)) {
                        throw new IllegalStateException("Conflicting contract component components." + section + "." + key);
                    }
                } else {
                    baseSection.put(key, copyValue(incoming));
                }
            }
        }
    }

    private static boolean hasKeyIgnoreCase(Map<String, Object> map, String candidate) {
        for (String existing : map.keySet()) {
            if (existing.equalsIgnoreCase(candidate)) return true;
        }
        return false;
    }

    private static boolean deepEquals(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            if (ma.size() != mb.size()) return false;
            for (Map.Entry<?, ?> entry : ma.entrySet()) {
                Object key = entry.getKey();
                if (!mb.containsKey(key) || !deepEquals(entry.getValue(), mb.get(key))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List<?> la && b instanceof List<?> lb) {
            if (la.size() != lb.size()) return false;
            for (int i = 0; i < la.size(); i++) {
                if (!deepEquals(la.get(i), lb.get(i))) return false;
            }
            return true;
        }
        if (a instanceof Number na && b instanceof Number nb) {
            return new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString())) == 0;
        }
        return Objects.equals(a, b);
    }

    private static Object prune(Object value) {
        if (value instanceof List<?> values) {
            return values.stream().map(OpenApiTool::prune).toList();
        }
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> {
                String name = key.toString();
                if (item instanceof Map<?, ?> || !PRUNED_METADATA_KEYS.contains(name)) {
                    result.put(name, prune(item));
                }
            });
            return result;
        }
        return value;
    }

    private static Map<String, Object> copyMap(Map<?, ?> source) {
        var copy = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> copy.put(key.toString(), copyValue(value)));
        return copy;
    }

    private static List<Object> copyList(List<?> source) {
        var copy = new ArrayList<Object>(source.size());
        for (Object item : source) {
            copy.add(copyValue(item));
        }
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> map) return copyMap(map);
        if (value instanceof List<?> list) return copyList(list);
        return value;
    }

    private static Map<String, Object> loadYamlFile(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("OpenAPI YAML file not found: " + path);
        }
        return parseYamlMap(Files.readString(path, StandardCharsets.UTF_8), path.toString());
    }

    private static Map<String, Object> loadYamlClasspath(String resourcePath) throws IOException {
        try (InputStream input = openResource(resourcePath)) {
            if (input == null) {
                throw new IllegalStateException("Missing classpath OpenAPI YAML resource: " + resourcePath);
            }
            String raw = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            return parseYamlMap(raw, resourcePath);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseYamlMap(String content, String source) {
        Object loaded = new Yaml().load(content);
        if (!(loaded instanceof Map<?, ?> map)) {
            throw new IllegalStateException("OpenAPI YAML root must be a mapping: " + source);
        }
        return copyMap((Map<Object, Object>) map);
    }

    private static InputStream openResource(String resourcePath) {
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        if (contextLoader != null) {
            InputStream stream = contextLoader.getResourceAsStream(resourcePath);
            if (stream != null) return stream;
        }
        ClassLoader ownLoader = OpenApiTool.class.getClassLoader();
        if (ownLoader != null) {
            InputStream stream = ownLoader.getResourceAsStream(resourcePath);
            if (stream != null) return stream;
        }
        return OpenApiTool.class.getResourceAsStream("/" + resourcePath);
    }

    private static String dumpYaml(Map<String, Object> document) {
        var options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        options.setSplitLines(false);
        return new Yaml(options).dump(document);
    }

    private static void writeParentAndFile(Path target, String content) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    private static String usage() {
        return """
                Usage:
                  OpenApiTool yaml-to-json <inputYaml> <outputJson>
                  OpenApiTool merge-yaml <outputYaml> [--base-classpath] [--base <baseYaml>] <extYaml...>
                """.stripTrailing();
    }
}
