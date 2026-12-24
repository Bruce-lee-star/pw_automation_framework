package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 迁移快照校验与历史发现工具：供 Reactor 编排层与比对器共享同一套
 * 「可用 snapshot / 角色 / 同址 / 完整性」判定，避免多个入口产生口径漂移。
 */
public final class ComparePlan {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ComparePlan() {
    }

    /**
     * Same-host upgrades reuse the newest valid baseline snapshot already present under the
     * automatic report root.
     */
    public static Path discoverHistoricalBaseline(Path reportRoot, String expectedBaselineUri) {
        if (reportRoot == null) {
            return null;
        }
        Path normalizedRoot = reportRoot.toAbsolutePath().normalize();
        List<Candidate> candidates = new ArrayList<>();
        for (String sub : List.of("api-compare", "migration")) {
            Path base = normalizedRoot.resolve(sub);
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (var stream = Files.walk(base, 8)) {
                for (Path file : stream.filter(Files::isRegularFile)
                        .filter(f -> "snapshot.json".equals(f.getFileName().toString())).toList()) {
                    Path roleDir = file.getParent();
                    if (roleDir == null || !isBaselineRolePath(roleDir)) {
                        continue;
                    }
                    candidates.add(new Candidate(roleDir.toAbsolutePath().normalize()));
                }
            } catch (IOException ignored) {
                // Best-effort discovery; caller reports a clear input error if none is usable.
            }
        }
        candidates.sort(Comparator
                .comparingLong(Candidate::modifiedMillis)
                .thenComparing(candidate -> candidate.dir().toString())
                .reversed());
        for (Candidate candidate : candidates) {
            if (isUsableBaselineSnapshot(candidate.dir(), expectedBaselineUri)) {
                return candidate.dir();
            }
        }
        return null;
    }

    /**
     * 校验候选历史快照：snapshot 必须是合法且非空的 JSON 数组；meta/run 存在时必须可解析、
     * 标记为 Baseline 且已完整合并、无采集错误；run.host 存在时必须与当前 Baseline 同址。
     * 任何一个候选损坏时只跳过该候选，由调用方继续寻找更旧的有效快照。
     */
    private static boolean isBaselineRolePath(Path roleDir) {
        Path name = roleDir.getFileName();
        if (name != null && "baseline".equalsIgnoreCase(name.toString())) {
            return true;
        }
        Path parent = roleDir.getParent();
        return name != null && parent != null
                && "snapshot".equalsIgnoreCase(name.toString())
                && parent.getFileName() != null
                && "baseline".equalsIgnoreCase(parent.getFileName().toString());
    }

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

    private record Candidate(Path dir) {
        long modifiedMillis() {
            try {
                FileTime time = Files.getLastModifiedTime(dir.resolve("snapshot.json"));
                return time.toMillis();
            } catch (IOException e) {
                return Long.MIN_VALUE;
            }
        }
    }
}