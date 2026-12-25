package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReactorCompareCoordinatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASELINE = "http://legacy.example.com";
    private static final String TARGET = "http://target.example.com";

    @TempDir
    Path root;

    private final List<RoundInvocation> invocations = new ArrayList<>();

    private ReactorContext context(List<String> args, String target, String baseline) {
        Path reportRoot = root.resolve("target").resolve("reports");
        return new ReactorContext(root, reportRoot, Path.of("mvn.cmd"), args,
                Map.of("PW_API_COMPARE_PHASE", ""), target, baseline);
    }

    private int handle(RoundInvocation invocation, int cleanExit, int baselineExit, int targetExit) throws IOException {
        invocations.add(invocation);
        String label = invocation.label();
        if ("clean".equals(label)) {
            return cleanExit;
        }
        Path reportOutput = Path.of(invocation.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
        String host = invocation.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL);
        if ("baseline".equals(label)) {
            writeSnapshot(reportOutput, "modA", "run-base", "baseline", "BASELINE", host,
                    "TDD|payment|/orders/1001", "{\"id\":1001,\"status\":\"NEW\"}");
            Files.createDirectories(reportOutput);
            Files.writeString(reportOutput.resolve("index.html"), "baseline-index", StandardCharsets.UTF_8);
            return baselineExit;
        }
        if ("target".equals(label)) {
            writeSnapshot(reportOutput, "modA", "run-target", "candidate", "CANDIDATE", host,
                    "TDD|payment|/orders/1001", "{\"id\":1001,\"status\":\"NEW\"}");
            Files.createDirectories(reportOutput);
            Files.writeString(reportOutput.resolve("index.html"), "target-index", StandardCharsets.UTF_8);
            Path outcome = reportOutput.resolve("outcomes").resolve("c1");
            Files.createDirectories(outcome);
            Files.writeString(outcome.resolve("c1.json"), "{\"outcomeId\":\"c1\",\"name\":\"case-t\","
                    + "\"result\":\"PASSED\"}", StandardCharsets.UTF_8);
            return targetExit;
        }
        throw new IllegalStateException("unexpected round " + label);
    }

    @Test
    @DisplayName("clean 只执行一次；Baseline/Target 串行、隔离报告根、剥离 clean 并发布 Target 主报告")
    void cleanOnceAndSerialRoundsWithIsolatedReports() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv ->
                handle(inv, 0, 0, 0));
        int exit = coordinator.coordinate(context(
                List.of("clean", "verify", "-Pprod", "-DFULL_HOST_URL=http://ci-old.example.com"),
                TARGET, BASELINE));

        assertThat(exit).isZero();
        assertThat(invocations).extracting(RoundInvocation::label)
                .containsExactly("clean", "baseline", "target");

        RoundInvocation clean = invocations.get(0);
        assertThat(clean.command()).contains("clean");
        assertThat(clean.command()).doesNotContain("verify");
        assertThat(clean.environment().get(ReactorCompareCoordinator.ENV_PHASE)).isEqualTo("CLEAN");

        RoundInvocation baseline = invocations.get(1);
        RoundInvocation target = invocations.get(2);
        assertThat(baseline.command()).doesNotContain("clean");
        assertThat(target.command()).doesNotContain("clean");
        assertThat(baseline.command()).contains("-Pprod");
        assertThat(target.command()).contains("-Pprod");
        assertThat(baseline.environment().get(ReactorCompareCoordinator.ENV_PHASE)).isEqualTo("BASELINE");
        assertThat(target.environment().get(ReactorCompareCoordinator.ENV_PHASE)).isEqualTo("TARGET");
        assertThat(baseline.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL)).isEqualTo(BASELINE);
        assertThat(target.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL)).isEqualTo(TARGET);
        assertThat(baseline.command().get(baseline.command().size() - 2))
                .isEqualTo("-DFULL_HOST_URL=" + BASELINE);
        assertThat(target.command().get(target.command().size() - 2))
                .isEqualTo("-DFULL_HOST_URL=" + TARGET);
        assertThat(baseline.command()).doesNotContain("-DFULL_HOST_URL=http://ci-old.example.com");
        assertThat(baseline.command().get(baseline.command().size() - 2))
                .isEqualTo("-DFULL_HOST_URL=" + BASELINE);

        Path baselineOut = Path.of(baseline.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
        Path targetOut = Path.of(target.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
        assertThat(baselineOut).isNotEqualTo(targetOut);

        Path reportRoot = root.resolve("target").resolve("reports");
        assertThat(Files.readString(reportRoot.resolve("index.html"), StandardCharsets.UTF_8))
                .isEqualTo("target-index");
        JsonNode pointer = MAPPER.readTree(Files.readString(
                reportRoot.resolve("api-compare").resolve("latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("OK");
        assertThat(pointer.path("verdict").asText()).isEqualTo("EQUAL");
        Path html = reportRoot.resolve(pointer.path("reportHtml").asText());
        assertThat(html).isRegularFile();
        String cid = pointer.path("comparisonId").asText();
        Path comparison = reportRoot.resolve("api-compare").resolve(cid);
        assertThat(comparison.resolve("baseline").resolve("snapshots")).isDirectory();
        assertThat(comparison.resolve("target").resolve("snapshots")).isDirectory();
        assertThat(comparison.resolve("logs").resolve("baseline.log")).isRegularFile();
        assertThat(comparison.resolve("logs").resolve("target.log")).isRegularFile();
        assertThat(comparison.resolve("logs").resolve("clean.log")).isRegularFile();
        assertThat(comparison.resolve("compare-manifest.json")).isRegularFile();
        // Workspace is cleaned up after successful publication.
        assertThat(root.resolve("target").resolve("pw-compare").resolve(cid)).doesNotExist();
    }

    @Test
    @DisplayName("compare-only 输出根：无 per-case JSON 时也在配置根补建 index/email 与资产并接线")
    void compareOnlyRootPublishesWiredIndexEmailAndAssets() throws Exception {
        String baseRunId = testRunId(java.time.Instant.now().minusSeconds(120));
        String targetRunId = testRunId(java.time.Instant.now());
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            Path reportOutput = Path.of(inv.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
            String host = inv.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL);
            boolean baseline = "baseline".equals(inv.label());
            writeSnapshot(reportOutput, "modA", baseline ? baseRunId : targetRunId,
                    baseline ? "baseline" : "candidate", baseline ? "BASELINE" : "CANDIDATE", host,
                    "TDD|payment|/orders/1001", "{\"id\":1001}");
            return 0;
        });
        Path reportRoot = root.resolve("target/api-compare-e2e-equal");
        ReactorContext context = new ReactorContext(root, reportRoot, Path.of("mvn.cmd"),
                List.of("verify"), Map.of("PW_API_COMPARE_PHASE", ""), TARGET, BASELINE);

        int exit = coordinator.coordinate(context);

        assertThat(exit).isZero();
        JsonNode pointer = MAPPER.readTree(Files.readString(
                reportRoot.resolve("api-compare/latest.json"), StandardCharsets.UTF_8));
        String html = pointer.path("reportHtml").asText();
        assertThat(html).startsWith("api-compare/").endsWith("/migration-report.html");
        assertThat(pointer.path("baseline").path("runId").asText()).isEqualTo(baseRunId);
        assertThat(pointer.path("target").path("runId").asText()).isEqualTo(targetRunId);
        assertThat(reportRoot.resolve(html)).isRegularFile();
        assertThat(Files.readString(reportRoot.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("data-section=\"migration-entry\"")
                .contains("href=\"" + html + "\"")
                .contains("href=\"assets/report-v2.css\"");
        assertThat(Files.readString(reportRoot.resolve("email-report.html"), StandardCharsets.UTF_8))
                .contains("data-section=\"migration-summary\"")
                .contains("API Migration:");
        assertThat(reportRoot.resolve("assets/report-v2.css")).isRegularFile();
    }

    @Test
    @DisplayName("clean 失败时临时 clean 日志必须清理，不能遗留在系统临时目录")
    void failedCleanRemovesTemporaryCleanLog() throws Exception {
        List<Path> cleanLogs = new ArrayList<>();
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            if ("clean".equals(inv.label())) {
                cleanLogs.add(inv.logFile());
                return 5;
            }
            return 0;
        });
        int exit = coordinator.coordinate(context(List.of("clean", "verify"), TARGET, BASELINE));

        assertThat(exit).isEqualTo(5);
        assertThat(cleanLogs).hasSize(1);
        assertThat(cleanLogs.get(0)).doesNotExist();
    }

    @Test
    @DisplayName("Target 普通用例失败：仍生成对比报告，但退出码回传为非零（不假绿）")
    void targetFailurePropagatesExitCode() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv ->
                handle(inv, 0, 0, 7));
        int exit = coordinator.coordinate(context(List.of("test"), TARGET, BASELINE));

        assertThat(exit).isEqualTo(7);
        assertThat(invocations).extracting(RoundInvocation::label).containsExactly("baseline", "target");
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("OK");
        assertThat(pointer.path("reportHtml").asText()).isNotBlank();
    }

    @Test
    @DisplayName("Baseline 无有效快照：写明确错误指针并返回失败退出码")
    void missingBaselineSnapshotWritesErrorPointer() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            if ("clean".equals(inv.label())) {
                return 0;
            }
            return 4;
        });
        int exit = coordinator.coordinate(context(List.of("clean", "verify"), TARGET, BASELINE));

        assertThat(exit).isEqualTo(4);
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("ERROR");
        assertThat(pointer.path("error").asText()).contains("Baseline round produced no usable snapshot");
    }

    @Test
    @DisplayName("多模块：按模块汇总快照并在报告中保持两条 API 记录")
    void multiModuleSnapshotsAreAggregated() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv ->
                handleMultiModule(inv));
        int exit = coordinator.coordinate(context(List.of("test"), TARGET, BASELINE));

        assertThat(exit).isZero();
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        JsonNode summary = pointer.path("summary");
        assertThat(summary.path("totalApis").asInt()).isEqualTo(2);
        assertThat(summary.path("verdict").asText()).isEqualTo("EQUAL");
    }

    private int handleMultiModule(RoundInvocation invocation) throws IOException {
        invocations.add(invocation);
        Path reportOutput = Path.of(invocation.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
        String host = invocation.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL);
        boolean baseline = "baseline".equals(invocation.label());
        String roleDir = baseline ? "baseline" : "candidate";
        String roleMeta = baseline ? "BASELINE" : "CANDIDATE";
        String run = baseline ? "run-b" : "run-t";
        writeSnapshot(reportOutput, "modA", run, roleDir, roleMeta, host,
                "TDD|case-a|payment|/orders/1001", "{\"id\":1001}");
        writeSnapshot(reportOutput, "modB", run, roleDir, roleMeta, host,
                "TDD|payment|/orders/1001", "{\"id\":1001}");
        Files.createDirectories(reportOutput);
        Files.writeString(reportOutput.resolve("index.html"), "index-" + roleDir, StandardCharsets.UTF_8);
        return 0;
    }

    @Test
    @DisplayName("两轮测试通过但契约差异为 FAIL：外层返回非零门禁退出码，报告仍完整发布")
    void blockingVerdictFailsOuterBuild() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            Path reportOutput = Path.of(inv.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
            String host = inv.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL);
            boolean baseline = "baseline".equals(inv.label());
            writeSnapshot(reportOutput, "modA", baseline ? "run-base" : "run-target",
                    baseline ? "baseline" : "candidate", baseline ? "BASELINE" : "CANDIDATE", host,
                    "TDD|payment|/orders/1001",
                    baseline ? "{\"id\":1001,\"status\":\"NEW\"}" : "{\"id\":1001,\"status\":\"DONE\"}");
            Files.createDirectories(reportOutput);
            Files.writeString(reportOutput.resolve("index.html"), baseline ? "baseline-index" : "target-index",
                    StandardCharsets.UTF_8);
            return 0;
        });

        int exit = coordinator.coordinate(context(List.of("test"), TARGET, BASELINE));

        assertThat(exit).isEqualTo(ReactorCompareCoordinator.EXIT_COMPARE_FAILED);
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("OK");
        assertThat(pointer.path("verdict").asText()).isEqualTo("FAIL");
        assertThat(root.resolve("target/reports").resolve(pointer.path("reportHtml").asText()))
                .isRegularFile();
    }

    @Test
    @DisplayName("门禁矩阵：仅 EQUAL / PASS_WITH_WARN 放行，FAIL / INCONCLUSIVE fail-closed")
    void verdictExitCodeIsFailClosed() {
        assertThat(ReactorCompareCoordinator.verdictExitCode(
                com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator.Verdict.EQUAL))
                .isZero();
        assertThat(ReactorCompareCoordinator.verdictExitCode(
                com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator.Verdict.PASS_WITH_WARN))
                .isZero();
        assertThat(ReactorCompareCoordinator.verdictExitCode(
                com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator.Verdict.FAIL))
                .isEqualTo(ReactorCompareCoordinator.EXIT_COMPARE_FAILED);
        assertThat(ReactorCompareCoordinator.verdictExitCode(
                com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator.Verdict.INCONCLUSIVE))
                .isEqualTo(ReactorCompareCoordinator.EXIT_COMPARE_FAILED);
    }

    @Test
    @DisplayName("同一模块多 Fork 产生多个 runId：全部合入同一轮证据而不丢记录")
    void multiForkRunsInSameModuleAreAggregated() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            Path reportOutput = Path.of(inv.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
            String host = inv.environment().get(ReactorCompareCoordinator.ENV_FULL_HOST_URL);
            boolean baseline = "baseline".equals(inv.label());
            String roleDir = baseline ? "baseline" : "candidate";
            String roleMeta = baseline ? "BASELINE" : "CANDIDATE";
            String runPrefix = baseline ? "run-b-" : "run-t-";
            writeSnapshot(reportOutput, "root", runPrefix + "fork1", roleDir, roleMeta, host,
                    "TDD|case-a|payment|/orders/1001", "{\"id\":1001}");
            writeSnapshot(reportOutput, "root", runPrefix + "fork2", roleDir, roleMeta, host,
                    "TDD|case-b|payment|/orders/1002", "{\"id\":1002}");
            Files.createDirectories(reportOutput);
            Files.writeString(reportOutput.resolve("index.html"), "index", StandardCharsets.UTF_8);
            return 0;
        });

        int exit = coordinator.coordinate(context(List.of("test"), TARGET, BASELINE));

        assertThat(exit).isZero();
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("summary").path("totalApis").asInt()).isEqualTo(2);
        assertThat(pointer.path("summary").path("verdict").asText()).isEqualTo("EQUAL");
    }

    @Test
    @DisplayName("同址升级：复用历史 Baseline 快照，只执行 Target 轮，不重复执行 clean")
    void sameHostReusesHistoricalBaselineAndSkipsClean() throws Exception {
        Path reportRoot = root.resolve("target").resolve("reports");
        Path historical = reportRoot.resolve("api-compare/old/baseline/snapshots/modA/run-old/baseline");
        writeSnapshotAt(historical, "BASELINE", BASELINE,
                "TDD|case-a|payment|/orders/1001", "{\"id\":1001}");

        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            assertThat(inv.label()).isEqualTo("target");
            Path reportOutput = Path.of(inv.environment().get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
            writeSnapshot(reportOutput, "modA", "run-target", "candidate", "CANDIDATE", BASELINE,
                    "TDD|case-a|payment|/orders/1001", "{\"id\":1001}");
            Files.createDirectories(reportOutput);
            Files.writeString(reportOutput.resolve("index.html"), "target-index", StandardCharsets.UTF_8);
            return 0;
        });

        int exit = coordinator.coordinate(context(List.of("clean", "verify"), BASELINE, BASELINE));

        assertThat(exit).isZero();
        assertThat(invocations).extracting(RoundInvocation::label).containsExactly("target");
        JsonNode pointer = MAPPER.readTree(Files.readString(
                reportRoot.resolve("api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("OK");
        assertThat(pointer.path("verdict").asText()).isEqualTo("EQUAL");
    }

    @Test
    @DisplayName("同址升级但无历史快照：明确失败并写错误指针")
    void sameHostWithoutHistoricalBaselineFailsClearly() throws Exception {
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            return 0;
        });
        int exit = coordinator.coordinate(context(List.of("verify"), BASELINE, BASELINE));

        assertThat(exit).isNotZero();
        assertThat(invocations).isEmpty();
        JsonNode pointer = MAPPER.readTree(Files.readString(
                root.resolve("target/reports/api-compare/latest.json"), StandardCharsets.UTF_8));
        assertThat(pointer.path("status").asText()).isEqualTo("ERROR");
        assertThat(pointer.path("error").asText()).contains("no usable historical baseline");
        String error = pointer.path("error").asText();
        assertThat(error).doesNotContain(root.toString());
        assertThat(error).doesNotContain(root.toString().replace('\\', '/'));
    }

    @Test
    @DisplayName("报告根包含工作区时不得在发布前删掉工作区")
    void reportRootContainingWorkspaceDoesNotLoseTargetReports() throws Exception {
        ReactorContext context = new ReactorContext(root, root.resolve("target"),
                Path.of("mvn.cmd"), List.of("test"), Map.of("PW_API_COMPARE_PHASE", ""),
                TARGET, BASELINE);
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> handle(inv, 0, 0, 0));

        int exit = coordinator.coordinate(context);

        assertThat(exit).isZero();
        assertThat(Files.readString(root.resolve("target").resolve("index.html"), StandardCharsets.UTF_8))
                .isEqualTo("target-index");
        assertThat(Files.isRegularFile(root.resolve("target/api-compare/latest.json"))).isTrue();
    }

    @Test
    @DisplayName("报告根包含 Reactor 根时拒绝编排，防止发布阶段删除源码与模块目录")
    void reportRootContainingReactorRootIsRejected() throws Exception {
        Path pom = root.resolve("pom.xml");
        Files.writeString(pom, "<project/>", StandardCharsets.UTF_8);
        Path src = Files.createDirectories(root.resolve("src")).resolve("Main.java");
        Files.writeString(src, "class Main {}", StandardCharsets.UTF_8);
        ReactorContext context = new ReactorContext(root, root, Path.of("mvn.cmd"), List.of("test"),
                Map.of("PW_API_COMPARE_PHASE", ""), TARGET, BASELINE);
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> handle(inv, 0, 0, 0));

        assertThatThrownBy(() -> coordinator.coordinate(context))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("report output");
        assertThat(invocations).isEmpty();
        assertThat(Files.readString(pom, StandardCharsets.UTF_8)).isEqualTo("<project/>");
        assertThat(Files.readString(src, StandardCharsets.UTF_8)).isEqualTo("class Main {}");
    }

    @Test
    @DisplayName("报告根指向子模块/工程目录时必须拒绝，防止发布清理删除 pom.xml 与源码")
    void reportRootPointingToModuleProjectIsRejected() throws Exception {
        Path module = Files.createDirectories(root.resolve("pw-reports"));
        Path pom = module.resolve("pom.xml");
        Files.writeString(pom, "<project/>", StandardCharsets.UTF_8);
        Path src = Files.createDirectories(module.resolve("src")).resolve("Main.java");
        Files.writeString(src, "class Main {}", StandardCharsets.UTF_8);
        ReactorContext context = new ReactorContext(root, module, Path.of("mvn.cmd"), List.of("test"),
                Map.of("PW_API_COMPARE_PHASE", ""), TARGET, BASELINE);
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> handle(inv, 0, 0, 0));

        assertThatThrownBy(() -> coordinator.coordinate(context))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("report output");
        assertThat(invocations).isEmpty();
        assertThat(Files.readString(pom, StandardCharsets.UTF_8)).isEqualTo("<project/>");
        assertThat(Files.readString(src, StandardCharsets.UTF_8)).isEqualTo("class Main {}");
    }

    @Test
    @DisplayName("报告根指向 Reactor 内非 target 目录时必须拒绝，防止发布清理误删任意文件")
    void reportRootOutsideTargetInsideReactorIsRejected() throws Exception {
        Path custom = Files.createDirectories(root.resolve("docs"));
        Path keep = custom.resolve("notes.txt");
        Files.writeString(keep, "keep", StandardCharsets.UTF_8);
        ReactorContext context = new ReactorContext(root, custom, Path.of("mvn.cmd"), List.of("test"),
                Map.of("PW_API_COMPARE_PHASE", ""), TARGET, BASELINE);
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> handle(inv, 0, 0, 0));

        assertThatThrownBy(() -> coordinator.coordinate(context))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("report output");
        assertThat(invocations).isEmpty();
        assertThat(Files.readString(keep, StandardCharsets.UTF_8)).isEqualTo("keep");
    }

    @Test
    @DisplayName("同址升级无历史快照提前返回时，也必须清理 target/pw-compare 工作区")
    void sameHostWithoutHistoricalBaselineCleansWorkspace() throws Exception {
        ReactorContext context = new ReactorContext(root, root.resolve("target/reports"),
                Path.of("mvn.cmd"), List.of("test"), Map.of("PW_API_COMPARE_PHASE", ""),
                TARGET, TARGET);
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            invocations.add(inv);
            return 0;
        });

        int exit = coordinator.coordinate(context);

        assertThat(exit).isEqualTo(ReactorCompareCoordinator.EXIT_EXECUTION_FAILED);
        assertThat(invocations).isEmpty();
        Path workspaceRoot = root.resolve("target/pw-compare");
        if (Files.exists(workspaceRoot)) {
            try (var children = Files.list(workspaceRoot)) {
                assertThat(children.toList()).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("工作区创建后日志目录初始化失败时，也必须清理 target/pw-compare 与临时 clean 日志")
    void workspaceIsCleanedWhenLogsDirectorySetupFails() throws Exception {
        Path reports = Files.createDirectories(root.resolve("target/reports"));
        Files.writeString(reports.resolve("api-compare"), "not-a-directory", StandardCharsets.UTF_8);
        List<Path> cleanLogs = new ArrayList<>();
        ReactorCompareCoordinator coordinator = new ReactorCompareCoordinator(inv -> {
            if ("clean".equals(inv.label())) {
                cleanLogs.add(inv.logFile());
            }
            invocations.add(inv);
            return 0;
        });

        assertThatThrownBy(() -> coordinator.coordinate(context(
                List.of("clean", "verify"), TARGET, BASELINE)))
                .isInstanceOf(IOException.class);

        Path workspaceRoot = root.resolve("target/pw-compare");
        if (Files.exists(workspaceRoot)) {
            try (var children = Files.list(workspaceRoot)) {
                assertThat(children.toList()).isEmpty();
            }
        }
        assertThat(cleanLogs).hasSize(1);
        assertThat(cleanLogs.get(0)).doesNotExist();
    }

    @Test
    @DisplayName("子进程轮次标记：扩展看到注入 phase 时不得递归编排")
    void childRoundIsDetected() {
        assertThat(ReactorCompareCoordinator.isChildRound(Map.of("PW_API_COMPARE_PHASE", "BASELINE"))).isTrue();
        assertThat(ReactorCompareCoordinator.isChildRound(Map.of("PW_API_COMPARE_PHASE", "TARGET"))).isTrue();
        assertThat(ReactorCompareCoordinator.isChildRound(Map.of())).isFalse();
        assertThat(ReactorCompareCoordinator.isChildRound(Map.of("PW_API_COMPARE_PHASE", " "))).isFalse();
    }

    @Test
    @DisplayName("命令行解析：Maven options/goals 分离，round 剥离 clean 并保留 -P/-pl/-am/-o")
    void parsesMavenCommandLine() {
        MavenCommandLine parsed = MavenCommandLine.parse(List.of(
                "-o", "-pl", "pw-reports", "-am", "-Pprod", "-Dfoo=bar", "clean", "verify"));
        assertThat(parsed.cleanRequested()).isTrue();
        assertThat(parsed.goals()).containsExactly("verify");
        assertThat(parsed.roundArgs()).containsExactly(
                "-o", "-pl", "pw-reports", "-am", "-Pprod", "-Dfoo=bar", "verify");
        assertThat(parsed.cleanArgs()).containsExactly(
                "-o", "-pl", "pw-reports", "-am", "-Pprod", "-Dfoo=bar", "clean");
        assertThat(parsed.hasBuildGoals()).isTrue();

        MavenCommandLine cleanOnly = MavenCommandLine.parse(List.of("clean"));
        assertThat(cleanOnly.hasBuildGoals()).isFalse();
    }

    @Test
    @DisplayName("命令行 tokenize：支持 MAVEN_CMD_LINE_ARGS 中的双引号与空格")
    void tokenizesQuotedCommandLine() {
        assertThat(PwApiCompareLifecycleParticipant.tokenize(
                "-o clean verify \"-Dfoo=a b\" -Dbar=c"))
                .containsExactly("-o", "clean", "verify", "-Dfoo=a b", "-Dbar=c");
    }

    private void writeSnapshot(Path reportOutput, String moduleKey, String runId, String roleDir,
                               String roleMeta, String host, String logicalKey, String responseBody)
            throws IOException {
        Path dir = reportOutput.resolve("migration").resolve(moduleKey).resolve(runId).resolve(roleDir);
        writeSnapshotAt(dir, roleMeta, host, logicalKey, responseBody);
    }

    private void writeSnapshotAt(Path dir, String roleMeta, String host, String logicalKey,
                                 String responseBody) throws IOException {
        Files.createDirectories(dir);
        String runId = dir.getParent() == null ? "run" : dir.getParent().getFileName().toString();
        Files.writeString(dir.resolve("meta.json"), "{\"schemaVersion\":\"3.0\",\"runId\":\"" + runId
                + "\",\"role\":\"" + roleMeta
                + "\",\"snapshotComplete\":true,\"captureError\":0}", StandardCharsets.UTF_8);
        ObjectNode record = record(dir, host, logicalKey, responseBody);
        ArrayNode records = MAPPER.createArrayNode();
        records.add(record);
        Files.writeString(dir.resolve("snapshot.json"), MAPPER.writeValueAsString(records), StandardCharsets.UTF_8);
        ObjectNode runDoc = MAPPER.createObjectNode();
        runDoc.put("schemaVersion", "3.0");
        ObjectNode run = runDoc.putObject("run");
        run.put("runId", dir.getParent() == null ? "run" : dir.getParent().getFileName().toString());
        run.put("role", roleMeta);
        run.put("host", host);
        run.put("snapshotComplete", true);
        run.put("captureError", 0);
        ArrayNode cases = runDoc.putArray("cases");
        ObjectNode c = cases.addObject();
        c.put("caseId", caseIdOf(logicalKey));
        c.put("logicalCaseKey", logicalKey);
        c.put("status", "PASSED");
        Files.writeString(dir.resolve("run.json"), MAPPER.writeValueAsString(runDoc), StandardCharsets.UTF_8);
    }

    static String caseIdOf(String logicalKey) {
        return "case-" + Integer.toHexString(logicalKey.hashCode());
    }

    /** 与 MigrationEvidenceSink / ReactorCompareCoordinator 一致的 yyyyMMdd-HHmmss-<pid> 标识格式。 */
    private static String testRunId(java.time.Instant instant) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(java.time.ZoneId.systemDefault()).format(instant)
                + "-" + ProcessHandle.current().pid();
    }

    private ObjectNode record(Path dir, String host, String logicalKey, String responseBody) throws IOException {
        ObjectNode r = MAPPER.createObjectNode();
        r.put("caseId", caseIdOf(logicalKey));
        r.put("logicalCaseKey", logicalKey);
        r.put("entityName", "payment");
        r.put("method", "POST");
        r.put("basePath", "/api");
        r.put("endpoint", "/orders/1001");
        r.put("occurrenceIndex", 0);
        r.put("url", host + "/api/orders/1001");
        r.put("kind", "REST");
        r.put("baseUri", host);
        ObjectNode request = r.putObject("request");
        request.putObject("headers").put("content-type", "application/json");
        request.putObject("pathParams").put("id", "1001");
        request.putObject("queryParams");
        request.putObject("formParams");
        request.putObject("cookies");
        request.putObject("body").put("sha256", "");
        ObjectNode response = r.putObject("response");
        response.put("responseCode", 200);
        response.put("status", "OK");
        response.putNull("error");
        response.putObject("headers").put("content-type", "application/json");
        response.putObject("cookies");
        response.set("body", body(dir, responseBody));
        r.putObject("cookieAttributes");
        r.put("elapsedMs", 12);
        r.put("bodyOverLimit", false);
        r.putNull("captureError");
        return r;
    }

    private ObjectNode body(Path dir, String content) throws IOException {
        com.hsbc.cmb.hk.dbb.automation.framework.report.migration.BodySidecarStore store =
                new com.hsbc.cmb.hk.dbb.automation.framework.report.migration.BodySidecarStore(dir, 256);
        com.hsbc.cmb.hk.dbb.automation.framework.report.migration.BodySidecarStore.BodyRef ref =
                store.write("resp", content);
        ObjectNode node = MAPPER.createObjectNode();
        node.put("sha256", ref.getSha256());
        node.put("bytes", ref.getBytes());
        node.put("preview", ref.getPreview());
        node.put("sidecar", ref.getSidecar());
        return node;
    }
}
