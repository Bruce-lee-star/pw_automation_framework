package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 分发包清单：只描述如何启动，不承载工具语义。 */
public record McpArtifactManifest(int schemaVersion,
                                  String version,
                                  int configSchemaVersion,
                                  String transport,
                                  String javaRequirement,
                                  String mainClass,
                                  String bridgeMainClass,
                                  Map<String, String> launchers,
                                  List<String> classpath) {

    public McpArtifactManifest {
        launchers = launchers == null ? Map.of() : Map.copyOf(launchers);
        classpath = classpath == null ? List.of() : List.copyOf(classpath);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 当前清单 schema。 */
    public static final int CURRENT_SCHEMA = 1;

    /** 从文件读取并校验。 */
    public static McpArtifactManifest parse(Path file) throws IOException {
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (!(node instanceof ObjectNode object)) {
            throw McpDistributionException.input("manifest.json must be a JSON object: " + file);
        }
        McpArtifactManifest manifest = new McpArtifactManifest(
                requiredInt(object, "schemaVersion"),
                requiredText(object, "version"),
                requiredInt(object, "configSchemaVersion"),
                requiredText(object, "transport"),
                optionalText(object, "java", ">=17"),
                requiredText(object, "mainClass"),
                requiredText(object, "bridgeMainClass"),
                readLaunchers(object),
                readClasspath(object));
        manifest.validate();
        return manifest;
    }

    /** 校验清单字段与 classpath 路径安全性。 */
    public void validate() {
        if (schemaVersion != CURRENT_SCHEMA) {
            throw McpDistributionException.input("unsupported manifest schemaVersion: " + schemaVersion);
        }
        if (configSchemaVersion != McpProjectConfig.CURRENT_SCHEMA) {
            throw McpDistributionException.input("unsupported configSchemaVersion: " + configSchemaVersion);
        }
        McpVersion.validate(version);
        if (!"stdio".equals(transport)) {
            throw McpDistributionException.input("only the stdio transport is supported, got: " + transport);
        }
        requireText(mainClass, "mainClass");
        requireText(bridgeMainClass, "bridgeMainClass");
        requireText(launchers.get("posix"), "launchers.posix");
        requireText(launchers.get("windows"), "launchers.windows");
        if (classpath.isEmpty()) {
            throw McpDistributionException.input("manifest.classpath must not be empty");
        }
        for (String entry : classpath) {
            String normalized = entry.replace('\\', '/');
            if (normalized.startsWith("/") || normalized.contains("..")
                    || !normalized.startsWith("lib/") || !normalized.endsWith(".jar")) {
                throw McpDistributionException.input("invalid manifest.classpath entry: " + entry);
            }
        }
    }

    private static Map<String, String> readLaunchers(ObjectNode object) {
        JsonNode node = object.get("launchers");
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input("manifest.launchers must be a JSON object");
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        return Map.copyOf(result);
    }

    private static List<String> readClasspath(ObjectNode object) {
        JsonNode node = object.get("classpath");
        if (node == null || !node.isArray()) {
            throw McpDistributionException.input("manifest.classpath must be an array");
        }
        List<String> result = new ArrayList<>();
        node.forEach(item -> result.add(item.asText()));
        return List.copyOf(result);
    }

    private static int requiredInt(ObjectNode object, String field) {
        JsonNode node = object.get(field);
        if (node == null || !node.canConvertToInt()) {
            throw McpDistributionException.input("manifest." + field + " must be an integer");
        }
        return node.intValue();
    }

    private static String requiredText(ObjectNode object, String field) {
        String value = optionalText(object, field, null);
        requireText(value, "manifest." + field);
        return value;
    }

    private static String optionalText(ObjectNode object, String field, String fallback) {
        JsonNode node = object.get(field);
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return fallback;
        }
        return node.asText().trim();
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw McpDistributionException.input(field + " must not be empty");
        }
    }
}
