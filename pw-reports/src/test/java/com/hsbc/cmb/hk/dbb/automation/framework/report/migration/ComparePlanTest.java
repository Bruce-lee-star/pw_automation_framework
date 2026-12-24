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
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ComparePlanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASELINE = "http://legacy.example.com";
    private static final String TARGET = "http://new.example.com";

    @TempDir
    Path root;

    private Path writeSnapshot(Path snapshotDir, String host, String role, boolean complete, long captureError,
                               String body) throws IOException {
        Files.createDirectories(snapshotDir);
        if ("NOT_JSON".equals(body)) {
            Files.writeString(snapshotDir.resolve("snapshot.json"), "not-json", StandardCharsets.UTF_8);
        } else {
            Files.writeString(snapshotDir.resolve("snapshot.json"), body, StandardCharsets.UTF_8);
        }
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
    @DisplayName("发现历史 Baseline：跳过损坏/未完成/含采集错误/角色错误/不同址候选，选最新有效快照")
    void discoverySkipsInvalidCandidatesAndPicksNewestValid() throws Exception {
        Path reportRoot = root.resolve("reports");
        Path older = writeSnapshot(reportRoot.resolve("api-compare/20261220-010000-1/baseline/snapshot"),
                BASELINE, "BASELINE", true, 0, validRecords(BASELINE));
        Path newerCorrupt = writeSnapshot(reportRoot.resolve("api-compare/20261221-010000-1/baseline/snapshot"),
                BASELINE, "BASELINE", true, 0, "NOT_JSON");
        Path newerIncomplete = writeSnapshot(reportRoot.resolve("api-compare/20261222-010000-1/baseline/snapshot"),
                BASELINE, "BASELINE", false, 0, validRecords(BASELINE));
        Path newerError = writeSnapshot(reportRoot.resolve("api-compare/20261223-010000-1/baseline/snapshot"),
                BASELINE, "BASELINE", true, 2, validRecords(BASELINE));
        Path newerWrongRole = writeSnapshot(reportRoot.resolve("api-compare/20261224-010000-1/baseline/snapshot"),
                BASELINE, "CANDIDATE", true, 0, validRecords(BASELINE));
        Path newerWrongHost = writeSnapshot(reportRoot.resolve("api-compare/20261225-010000-1/baseline/snapshot"),
                TARGET, "BASELINE", true, 0, validRecords(TARGET));
        Path legacy = writeSnapshot(reportRoot.resolve("migration/legacy-run/baseline"),
                BASELINE, "BASELINE", true, 0, validRecords(BASELINE));

        long baseTime = 1_000_000L;
        Files.setLastModifiedTime(older.resolve("snapshot.json"), FileTime.fromMillis(baseTime));
        Files.setLastModifiedTime(legacy.resolve("snapshot.json"), FileTime.fromMillis(baseTime - 1000));
        for (Path invalid : List.of(newerCorrupt, newerIncomplete, newerError, newerWrongRole, newerWrongHost)) {
            Files.setLastModifiedTime(invalid.resolve("snapshot.json"), FileTime.fromMillis(baseTime + 10_000));
        }

        assertThat(ComparePlan.discoverHistoricalBaseline(reportRoot, BASELINE)).isEqualTo(older);
    }

    @Test
    @DisplayName("新版目录无有效快照时可回退旧布局 migration/<run>/baseline")
    void fallsBackToLegacyLayout() throws Exception {
        Path reportRoot = root.resolve("reports");
        Path legacy = writeSnapshot(reportRoot.resolve("migration/old-run/baseline"),
                BASELINE, "BASELINE", true, 0, validRecords(BASELINE));
        writeSnapshot(reportRoot.resolve("api-compare/bad/baseline/snapshot"),
                BASELINE, "BASELINE", true, 0, "NOT_JSON");

        assertThat(ComparePlan.discoverHistoricalBaseline(reportRoot, BASELINE)).isEqualTo(legacy);
    }

    @Test
    @DisplayName("同 mtime 候选按路径确定性 tie-break（降序，不随文件系统遍历顺序漂移）")
    void tieBreakIsDeterministic() throws Exception {
        Path reportRoot = root.resolve("reports");
        Path a = writeSnapshot(reportRoot.resolve("api-compare/a/baseline/snapshot"),
                BASELINE, "BASELINE", true, 0, validRecords(BASELINE));
        Path z = writeSnapshot(reportRoot.resolve("api-compare/z/baseline/snapshot"),
                BASELINE, "BASELINE", true, 0, validRecords(BASELINE));
        long same = 2_000_000L;
        Files.setLastModifiedTime(a.resolve("snapshot.json"), FileTime.fromMillis(same));
        Files.setLastModifiedTime(z.resolve("snapshot.json"), FileTime.fromMillis(same));

        assertThat(ComparePlan.discoverHistoricalBaseline(reportRoot, BASELINE)).isEqualTo(z);
    }
}