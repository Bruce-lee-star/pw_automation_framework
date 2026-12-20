package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退出码矩阵（设计 §11.2）：COMPARE 一律 0；ENFORCE 对 FAIL / INCONCLUSIVE 都非零。
 *
 * <p>INCONCLUSIVE 非零是"禁止假绿"的落点：同 Host、快照缺失、采集异常都不许放行。</p>
 */
class MigrationExitCodeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LEGACY = "http://legacy.example.com";
    private static final String NEW = "http://new.example.com";

    @TempDir
    Path root;

    @AfterEach
    void clearMode() {
        System.clearProperty("api.migration.mode");
        System.clearProperty("api.migration.failure.on.missing");
    }

    private ObjectNode record(String caseId, String host, int code) {
        ObjectNode r = MAPPER.createObjectNode();
        r.put("caseId", caseId);
        r.put("logicalCaseKey", "TDD|ExitCodeTest|" + caseId + "|");
        r.put("entityName", "payment");
        r.put("method", "POST");
        r.put("basePath", "/api");
        r.put("endpoint", "/orders/1001");
        r.put("occurrenceIndex", 0);
        r.put("url", host + "/api/orders/1001");
        r.put("baseUri", host);
        r.putObject("request").putObject("headers");
        r.putObject("request").putObject("body").put("sha256", "");
        ObjectNode response = r.putObject("response");
        response.put("responseCode", code);
        response.putObject("headers");
        response.putObject("cookies");
        response.putObject("body").put("sha256", "");
        r.putObject("cookieAttributes");
        r.putNull("captureError");
        return r;
    }

    private Path role(String name, String host, int code, String runId) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("meta.json"), "{\"runId\":\"" + runId + "\"}", StandardCharsets.UTF_8);
        ArrayNode array = MAPPER.createArrayNode();
        array.add(record("deposit", host, code));
        Files.writeString(dir.resolve("snapshot.json"), MAPPER.writeValueAsString(array), StandardCharsets.UTF_8);
        return dir;
    }

    private String arg(Path p) {
        return p.toString();
    }

    @Test
    @DisplayName("COMPARE 模式：即使 FAIL 也返回 0（只出报告不拦流水线）")
    void compareModeAlwaysZero() throws IOException {
        Path base = role("baseline", LEGACY, 200, "run-base");
        Path cand = role("candidate", NEW, 500, "run-cand");

        int code = MigrationReportCli.run(new String[]{
                "--baseline", arg(base), "--candidate", arg(cand),
                "--out", arg(root.resolve("out")), "--mode", "COMPARE"
        });

        assertThat(code).isZero();
        assertThat(root.resolve("out").resolve("migration-report.json")).exists();
    }

    @Test
    @DisplayName("ENFORCE 模式：FAIL 返回 2")
    void enforceModeFailsOnDifference() throws IOException {
        Path base = role("baseline", LEGACY, 200, "run-base");
        Path cand = role("candidate", NEW, 500, "run-cand");

        int code = MigrationReportCli.run(new String[]{
                "--baseline", arg(base), "--candidate", arg(cand),
                "--out", arg(root.resolve("out")), "--mode", "ENFORCE"
        });

        assertThat(code).isEqualTo(MigrationReportCli.EXIT_GATE_FAILED);
    }

    @Test
    @DisplayName("ENFORCE 模式：INCONCLUSIVE（同 Host）同样返回 2，不得假绿")
    void enforceModeFailsOnInconclusive() throws IOException {
        Path base = role("baseline", LEGACY, 200, "run-base");
        Path cand = role("candidate", LEGACY, 200, "run-cand");

        int code = MigrationReportCli.run(new String[]{
                "--baseline", arg(base), "--candidate", arg(cand),
                "--out", arg(root.resolve("out")), "--mode", "ENFORCE"
        });

        assertThat(code).isEqualTo(MigrationReportCli.EXIT_GATE_FAILED);
    }

    @Test
    @DisplayName("ENFORCE 模式：一致则返回 0")
    void enforceModePassesWhenEqual() throws IOException {
        Path base = role("baseline", LEGACY, 200, "run-base");
        Path cand = role("candidate", NEW, 200, "run-cand");

        int code = MigrationReportCli.run(new String[]{
                "--baseline", arg(base), "--candidate", arg(cand),
                "--out", arg(root.resolve("out")), "--mode", "ENFORCE"
        });

        assertThat(code).isZero();
    }

    @Test
    @DisplayName("参数缺失：返回 3（用法错误与门禁失败必须区分）")
    void missingArgumentsReturnsUsage() throws IOException {
        assertThat(MigrationReportCli.run(new String[]{"--baseline", arg(root)})).isEqualTo(MigrationReportCli.EXIT_USAGE);
        assertThat(MigrationReportCli.run(new String[]{})).isEqualTo(MigrationReportCli.EXIT_USAGE);
    }

    @Test
    @DisplayName("--key=value 形式与空格分隔等价")
    void inlineValueFormIsAccepted() throws IOException {
        Path base = role("baseline", LEGACY, 200, "run-base");
        Path cand = role("candidate", NEW, 200, "run-cand");
        Path out = root.resolve("out");

        int code = MigrationReportCli.run(new String[]{
                "--baseline=" + base, "--candidate=" + cand, "--out=" + out, "--mode=COMPARE"
        });

        assertThat(code).isZero();
        assertThat(out.resolve("migration-report.html")).exists();
        String json = Files.readString(out.resolve("migration-report.json"), StandardCharsets.UTF_8);
        assertThat(json).contains("run-base").contains("run-cand");
    }
}