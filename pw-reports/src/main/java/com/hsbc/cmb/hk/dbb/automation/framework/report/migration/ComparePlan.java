package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 迁移快照校验工具：供 Reactor 编排层与比对器共享同一套
 * 「可用 snapshot / 角色 / 同址 / 完整性」判定，避免多个入口产生口径漂移。
 *
 * <p>历史快照发现由 {@code SnapshotCollector} 负责；本类只做单个快照目录的可用性判定。</p>
 */
public final class ComparePlan {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ComparePlan() {
    }

    /**
     * 校验候选快照：snapshot 必须是合法且非空的 JSON 数组；meta/run 存在时必须可解析、
     * 角色匹配且已完整合并、无采集错误；run.host 存在时必须与目标 base URI 同址。
     */
    public static boolean isUsableBaselineSnapshot(Path snapshotDir, String expectedBaselineUri) {
        return isUsableSnapshot(snapshotDir, expectedBaselineUri, "BASELINE");
    }

    public static boolean isUsableTargetSnapshot(Path snapshotDir, String expectedTargetUri) {
        return isUsableSnapshot(snapshotDir, expectedTargetUri, "CANDIDATE");
    }

    private static boolean isUsableSnapshot(Path snapshotDir, String expectedUri, String expectedRole) {
        if (snapshotDir == null) {
            return false;
        }
        Path dir = snapshotDir.toAbsolutePath().normalize();
        Path snapshot = dir.resolve("snapshot.json");
        if (!Files.isRegularFile(snapshot) || !Files.isReadable(snapshot)) {
            return false;
        }
        try {
            if (Files.size(snapshot) == 0) {
                return false;
            }
            JsonNode records = MAPPER.readTree(Files.readString(snapshot, StandardCharsets.UTF_8));
            if (records == null || !records.isArray() || records.isEmpty()) {
                return false;
            }
            if (!validMeta(dir, expectedRole) || !validRun(dir, expectedUri, expectedRole)) {
                return false;
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean validMeta(Path dir, String expectedRole) throws IOException {
        Path metaFile = dir.resolve("meta.json");
        if (!Files.isRegularFile(metaFile)) {
            return true;
        }
        JsonNode meta = MAPPER.readTree(Files.readString(metaFile, StandardCharsets.UTF_8));
        if (meta == null || !meta.isObject()) {
            return false;
        }
        if (meta.has("snapshotComplete") && !meta.path("snapshotComplete").asBoolean(false)) {
            return false;
        }
        if (meta.path("captureError").asLong(0) > 0) {
            return false;
        }
        if (meta.has("role") && !roleMatches(meta.path("role").asText(""), expectedRole)) {
            return false;
        }
        return true;
    }

    private static boolean validRun(Path dir, String expectedUri, String expectedRole) throws IOException {
        Path runFile = dir.resolve("run.json");
        if (!Files.isRegularFile(runFile)) {
            return true;
        }
        JsonNode doc = MAPPER.readTree(Files.readString(runFile, StandardCharsets.UTF_8));
        if (doc == null || !doc.isObject()) {
            return false;
        }
        JsonNode run = doc.path("run");
        if (!run.isObject()) {
            return true;
        }
        if (run.has("role") && !roleMatches(run.path("role").asText(""), expectedRole)) {
            return false;
        }
        if (run.has("snapshotComplete") && !run.path("snapshotComplete").asBoolean(false)) {
            return false;
        }
        if (run.path("captureError").asLong(0) > 0) {
            return false;
        }
        String host = run.path("host").asText("");
        if (expectedUri != null && !host.isBlank()) {
            return ApiCompareConfig.sameBaseUri(host, expectedUri);
        }
        return true;
    }

    private static boolean roleMatches(String actual, String expectedRole) {
        if (actual == null || actual.isBlank()) {
            return true;
        }
        if (expectedRole.equalsIgnoreCase(actual)) {
            return true;
        }
        return "BASELINE".equalsIgnoreCase(expectedRole) && "AUTO".equalsIgnoreCase(actual);
    }
}