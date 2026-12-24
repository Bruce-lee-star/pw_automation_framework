package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 单快照目录可用性校验契约（历史发现由 SnapshotCollector 负责）。 */
class ComparePlanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASELINE = "http://legacy.example.com";
    private static final String TARGET = "http://new.example.com";

    @TempDir
    Path root;

    private Path writeSnapshot(Path snapshotDir, String host, String role, boolean complete, long captureError,
                               String body) throws IOException {
        Files.createDirectories(snapshotDir);
        Files.writeString(snapshotDir.resolve("snapshot.json"), body, StandardCharsets.UTF_8);
        ObjectNode meta = MAPPER.createObjectNode();
        meta.put("schemaVersion", "3.0");
        meta.put("role", role);
        meta.put("snapshotComplete", complete);
        meta.put("captureError", captureError);
        Files.writeString(snapshotDir.resolve("meta.json"), MAPPER.writeValueAsString(meta),
                StandardCharsets.UTF_8);
        ObjectNode doc = MAPPER.createObjectNode();
        ObjectNode run = doc.putObject("run");
        run.put("role", role);
        run.put("host", host);
        run.put("snapshotComplete", complete);
        run.put("captureError", captureError);
        Files.writeString(snapshotDir.resolve("run.json"), MAPPER.writeValueAsString(doc),
                StandardCharsets.UTF_8);
        return snapshotDir;
    }

    private String validRecords(String host) throws IOException {
        ArrayNode array = MAPPER.createArrayNode();
        ObjectNode record = array.addObject();
        record.put("caseId", "c1");
        record.put("logicalCaseKey", "TDD|Case|api|/orders");
        record.put("method", "GET");
        record.put("endpoint", "/orders");
        record.put("occurrenceIndex", 0);
        record.put("baseUri", host);
        record.putObject("request");
        record.putObject("response").put("responseCode", 200);
        return MAPPER.writeValueAsString(array);
    }

    @Test
    @DisplayName("有效 Baseline 快照：角色、完整性、同址均满足时可用")
    void usableBaselineSnapshotIsAccepted() throws Exception {
        Path dir = writeSnapshot(root.resolve("baseline"), BASELINE, "BASELINE", true, 0,
                validRecords(BASELINE));

        assertThat(ComparePlan.isUsableBaselineSnapshot(dir, BASELINE)).isTrue();
        assertThat(ComparePlan.isUsableTargetSnapshot(dir, TARGET)).isFalse();
    }

    @Test
    @DisplayName("损坏/空/未完成/含采集错误/角色错误/不同址快照一律拒绝")
    void invalidSnapshotsAreRejected() throws Exception {
        Path corrupt = writeSnapshot(root.resolve("corrupt"), BASELINE, "BASELINE", true, 0, "NOT_JSON");
        Path empty = writeSnapshot(root.resolve("empty"), BASELINE, "BASELINE", true, 0, "[]");
        Path incomplete = writeSnapshot(root.resolve("incomplete"), BASELINE, "BASELINE", false, 0,
                validRecords(BASELINE));
        Path captureError = writeSnapshot(root.resolve("capture-error"), BASELINE, "BASELINE", true, 2,
                validRecords(BASELINE));
        Path wrongRole = writeSnapshot(root.resolve("wrong-role"), BASELINE, "CANDIDATE", true, 0,
                validRecords(BASELINE));
        Path wrongHost = writeSnapshot(root.resolve("wrong-host"), TARGET, "BASELINE", true, 0,
                validRecords(TARGET));

        assertThat(ComparePlan.isUsableBaselineSnapshot(corrupt, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(empty, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(incomplete, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(captureError, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(wrongRole, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(wrongHost, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(null, BASELINE)).isFalse();
    }

    @Test
    @DisplayName("有效 Target 快照按 CANDIDATE 角色校验，AUTO 仅兼容 Baseline")
    void targetRoleValidation() throws Exception {
        Path candidate = writeSnapshot(root.resolve("candidate"), TARGET, "CANDIDATE", true, 0,
                validRecords(TARGET));
        Path auto = writeSnapshot(root.resolve("auto"), BASELINE, "AUTO", true, 0,
                validRecords(BASELINE));

        assertThat(ComparePlan.isUsableTargetSnapshot(candidate, TARGET)).isTrue();
        assertThat(ComparePlan.isUsableTargetSnapshot(auto, BASELINE)).isFalse();
        assertThat(ComparePlan.isUsableBaselineSnapshot(auto, BASELINE)).isTrue();
    }
}
