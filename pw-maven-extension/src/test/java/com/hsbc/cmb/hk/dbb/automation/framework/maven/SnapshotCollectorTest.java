package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SnapshotCollectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    @Test
    @DisplayName("多模块汇总以 meta.json 为唯一权威计数，不叠加 run.json 展示副本")
    void aggregateUsesMetaCaptureErrorWithoutAddingRunCopy() throws IOException {
        Path modA = baselineDir("modA", "run-a", 3L, 9L);
        Path modB = baselineDir("modB", "run-b", 1L, 1L);

        Path aggregate = SnapshotCollector.aggregate(
                Map.of("modA", List.of(modA), "modB", List.of(modB)),
                root.resolve("aggregate-meta"), "BASELINE", "http://legacy.example.com");

        assertThat(captureErrorsOf(aggregate)).isEqualTo(4L);
    }

    @Test
    @DisplayName("meta.json 缺失 captureError 字段时才回退 run.json，且只回退一次")
    void aggregateFallsBackToRunCaptureErrorOnlyWhenMetaOmitsIt() throws IOException {
        Path modA = baselineDir("modA", "run-a", null, 3L);
        Path modB = baselineDir("modB", "run-b", 0L, 0L);

        Path aggregate = SnapshotCollector.aggregate(
                Map.of("modA", List.of(modA), "modB", List.of(modB)),
                root.resolve("aggregate-fallback"), "BASELINE", "http://legacy.example.com");

        assertThat(captureErrorsOf(aggregate)).isEqualTo(3L);
    }

    private long captureErrorsOf(Path aggregate) throws IOException {
        JsonNode meta = MAPPER.readTree(Files.readString(aggregate.resolve("meta.json"), StandardCharsets.UTF_8));
        JsonNode run = MAPPER.readTree(Files.readString(aggregate.resolve("run.json"), StandardCharsets.UTF_8));
        assertThat(run.path("run").path("captureError").asLong()).isEqualTo(meta.path("captureError").asLong());
        return meta.path("captureError").asLong();
    }

    private Path baselineDir(String module, String runId, Long metaCaptureError, long runCaptureError)
            throws IOException {
        Path dir = root.resolve(module).resolve(runId).resolve("baseline");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("snapshot.json"), "[]", StandardCharsets.UTF_8);
        ObjectNode meta = MAPPER.createObjectNode();
        meta.put("schemaVersion", "3.0");
        meta.put("role", "BASELINE");
        if (metaCaptureError != null) {
            meta.put("captureError", metaCaptureError);
        }
        Files.writeString(dir.resolve("meta.json"), MAPPER.writeValueAsString(meta), StandardCharsets.UTF_8);
        ObjectNode runDoc = MAPPER.createObjectNode();
        runDoc.put("schemaVersion", "3.0");
        ObjectNode run = runDoc.putObject("run");
        run.put("runId", runId);
        run.put("role", "BASELINE");
        run.put("captureError", runCaptureError);
        runDoc.putArray("cases");
        Files.writeString(dir.resolve("run.json"), MAPPER.writeValueAsString(runDoc), StandardCharsets.UTF_8);
        return dir;
    }
}
