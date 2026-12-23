package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** 安装回执：回答“当前这份版本来自哪里、校验值是多少、何时装”。 */
public record McpInstallReceipt(String version,
                                String installedAt,
                                String source,
                                String archiveSha256,
                                String manifestSha256,
                                int configSchemaVersion) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 创建回执。 */
    public static McpInstallReceipt create(String version, String source, String archiveSha256,
                                           String manifestSha256, int configSchemaVersion) {
        return new McpInstallReceipt(McpVersion.validate(version), Instant.now().toString(),
                source, archiveSha256, manifestSha256, configSchemaVersion);
    }

    /** 写入回执文件。 */
    public static void write(Path file, McpInstallReceipt receipt) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("version", receipt.version);
        node.put("installedAt", receipt.installedAt);
        node.put("source", receipt.source);
        node.put("archiveSha256", receipt.archiveSha256);
        node.put("manifestSha256", receipt.manifestSha256);
        node.put("configSchemaVersion", receipt.configSchemaVersion);
        McpFiles.atomicWrite(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n");
    }

    /** 读取回执文件。 */
    public static McpInstallReceipt read(Path file) throws IOException {
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input("receipt must be a JSON object: " + file);
        }
        Integer configSchemaVersion = McpJsonInts.of(node.get("configSchemaVersion"));
        if (configSchemaVersion == null || configSchemaVersion != McpProjectConfig.CURRENT_SCHEMA) {
            throw McpDistributionException.input("unsupported receipt configSchemaVersion in " + file
                    + "; this build understands " + McpProjectConfig.CURRENT_SCHEMA);
        }
        return new McpInstallReceipt(
                McpVersion.validate(node.path("version").asText()),
                node.path("installedAt").asText(),
                node.path("source").asText(),
                node.path("archiveSha256").asText(),
                node.path("manifestSha256").asText(),
                configSchemaVersion);
    }

    /** 列举版本时跳过损坏回执，不让一个坏文件阻断整个列表。 */
    public static String readQuietly(Path file) {
        try {
            return read(file).version();
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
