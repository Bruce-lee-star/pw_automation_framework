package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ValuePattern;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseFinishedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 证据落盘契约（设计 §6 / §9.2）：脱敏闸门只有一处、正文走 sidecar、分片合并后可被比对器读取。
 *
 * <p>关键断言是"明文密钥不得出现在磁盘上"——脱敏若漏在 sink 这一层，报告就是泄密通道。</p>
 */
class MigrationEvidenceSinkTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "Bearer super-secret-token-value";

    @TempDir
    Path outputRoot;

    private MigrationEvidenceSink sink;

    /** 每个用例独占 run 目录：分片文件名按 pid/thread/seq 递增，复用目录会串读上一个用例的残留。 */
    private String runId;

    @BeforeEach
    void setUp() {
        runId = "run-" + java.util.UUID.randomUUID();
        System.setProperty("pw.report.output", outputRoot.toString());
        System.setProperty("pw.internal.compare.phase", "BASELINE");
        System.setProperty("api.compare.target.base-uri", "https://target.example");
        sink = MigrationEvidenceSink.getDefault();
        sink.resetForTest();
        sink.useRunIdForTest(runId);
        sink.tuneForTest(32, 1, null);
    }

    @AfterEach
    void tearDown() {
        for (String key : new String[]{"pw.report.output", "pw.internal.compare.phase",
                "api.compare.target.base-uri"}) {
            System.clearProperty(key);
        }
        sink.resetForTest();
    }

    private ApiCallEvidence evidence(String responseBody) {
        return evidence(responseBody, ApiComparisonPolicy.empty());
    }

    private ApiCallEvidence evidence(String responseBody, ApiComparisonPolicy policy) {
        return ApiCallEvidence.builder()
                .caseId("deposit-happy-path")
                .logicalCaseKey("TDD|DepositTest|happyPath|")
                .stepId("step-1")
                .occurrenceIndex(0)
                .entityName("payment")
                .method("POST")
                .basePath("/api")
                .endpoint("/orders")
                .url("http://legacy.example.com/api/orders")
                .kind("REST")
                .baseUri("http://legacy.example.com")
                .requestHeaders(Map.of("Authorization", SECRET, "Content-Type", "application/json"))
                .responseHeaders(Map.of("Set-Cookie", "SESSION=abc123; Path=/; HttpOnly"))
                .responseCookies(Map.of("SESSION", "abc123"))
                .requestBody("{\"amount\":100}")
                .responseBody(responseBody)
                .responseCode(200)
                .status("OK")
                .elapsedMs(42)
                .startedAt("2026-12-16T10:00:00Z")
                .finishedAt("2026-12-16T10:00:01Z")
                .comparisonPolicy(policy)
                .build();
    }

    @Test
    @DisplayName("expectedStatus 属于测试结果轴：与 responseCode 分别落盘，不被比对策略吞掉")
    void expectedStatusIsPersistedSeparatelyFromComparison() throws IOException {
        sink.record(evidence("{\"id\":1}").toBuilder()
                .expectedStatus(200).responseCode(500).status("Internal Server Error").build());
        String content = Files.readString(firstPart(), StandardCharsets.UTF_8);
        assertThat(content).contains("\"expectedStatus\":200").contains("\"responseCode\":500");
    }

    @Test
    @DisplayName("落盘记录里不得出现明文密钥；敏感头被整值掩码")
    void sensitiveValuesNeverReachDisk() throws IOException {
        sink.record(evidence("{\"id\":1}\""));
        Path part = firstPart();
        String content = Files.readString(part, StandardCharsets.UTF_8);

        assertThat(content).doesNotContain("super-secret-token-value");
        assertThat(content).doesNotContain("SESSION=abc123");
        assertThat(content).contains("*****");
    }

    @Test
    @DisplayName("自定义脱敏规则同样作用于迁移证据，snapshot/sidecar 不留旁路")
    void customScrubPatternsApplyToMigrationEvidence() throws IOException {
        System.setProperty("pw.report.scrub.extra-patterns", "CUSTOM-[0-9]+");
        try {
            sink.record(evidence("{\"id\":\"CUSTOM-12345\"}"));
            String content = Files.readString(firstPart(), StandardCharsets.UTF_8);
            assertThat(content).doesNotContain("CUSTOM-12345");
            assertThat(content).contains("*****");
        } finally {
            System.clearProperty("pw.report.scrub.extra-patterns");
        }
    }

    @Test
    @DisplayName("代码专项比对策略随证据落盘：报告可解释哪些字段/头被忽略或归一")
    void comparisonPolicyIsPersistedInSnapshot() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .ignoreFields(" OrderNumber ")
                .ignorePaths("response.body.items[*].amount")
                .volatileFields(" X-Internal-Time ")
                .ignoreRequestHeaders(" X-Secret-Internal ")
                .normalizeRequestHeaderValues(ValuePattern.UUID, " X-Correlation-Uuid ");
        sink.record(evidence("{\"id\":1}", policy));

        JsonNode record = MAPPER.readTree(Files.readString(firstPart(), StandardCharsets.UTF_8).trim());
        JsonNode node = record.path("comparisonPolicy");
        assertThat(node.path("source").asText()).isEqualTo("CODE");
        assertThat(node.path("ignoreFields").get(0).asText()).isEqualTo("ordernumber");
        assertThat(node.path("ignorePaths").get(0).asText()).isEqualTo("response.body.items[*].amount");
        assertThat(node.path("volatileFields").get(0).asText()).isEqualTo("x-internal-time");
        assertThat(node.path("ignoredHeaders").get(0).asText()).isEqualTo("x-secret-internal");
        assertThat(node.path("headerValuePatterns").path("UUID").get(0).asText())
                .isEqualTo("x-correlation-uuid");
    }

    @Test
    @DisplayName("正文不截断：sidecar 保留全文，记录里只放 sha256/bytes/preview/sidecar")
    void bodyGoesToSidecarWithHash() throws IOException {
        // 正文用带空格的自然文本：连续 40+ 个纯字母会被 ScrubGate 的长 base64 规则整段掩码，
        // 那是脱敏的预期行为，不该拿来验证"是否截断"。
        String longBody = "lorem ipsum dolor sit amet consectetur adipiscing elit ".repeat(100);
        sink.record(evidence(longBody));

        JsonNode record = MAPPER.readTree(Files.readString(firstPart(), StandardCharsets.UTF_8).trim());
        JsonNode body = record.path("response").path("body");
        assertThat(body.path("bytes").asLong()).isEqualTo(longBody.length());
        assertThat(body.path("sha256").asText()).hasSize(64);
        assertThat(body.path("preview").asText()).hasSize(32);
        assertThat(body.path("sidecar").asText()).startsWith("bodies/");
        assertThat(body.has("text")).isFalse();

        String sidecarPath = body.path("sidecar").asText();
        assertThat(Files.readString(sink.roleDir().resolve(sidecarPath), StandardCharsets.UTF_8))
                .isEqualTo(longBody);
    }

    @Test
    @DisplayName("合并：snapshot.json 成数组、分片被删除、meta.json 记全量计数")
    void mergeProducesSnapshotAndMeta() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        sink.record(evidence("{\"id\":2}"));

        Path snapshot = sink.merge();
        assertThat(snapshot).exists();
        JsonNode array = MAPPER.readTree(Files.readString(snapshot, StandardCharsets.UTF_8));
        assertThat(array.isArray()).isTrue();
        assertThat(array).hasSize(2);

        JsonNode meta = MAPPER.readTree(Files.readString(sink.roleDir().resolve("meta.json"),
                StandardCharsets.UTF_8));
        assertThat(meta.path("records").asLong()).isEqualTo(2);
        assertThat(meta.path("role").asText()).isEqualTo("BASELINE");
        assertThat(meta.path("runId").asText()).isEqualTo(runId);
        assertThat(meta.path("snapshotComplete").asBoolean()).isTrue();
        assertThat(meta.path("schemaVersion").asText()).isEqualTo("3.0");

        try (Stream<Path> stream = Files.list(sink.roleDir())) {
            assertThat(stream.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith("snapshot.part-"))).isEmpty();
        }
    }

    @Test
    @DisplayName("其它线程缓冲的分片也能被合并（退出钩子线程 ≠ 业务线程）")
    void mergeSeesRecordsBufferedOnOtherThreads() throws Exception {
        sink.tuneForTest(32, 200, null);

        Thread worker = new Thread(() -> {
            sink.record(evidence("{\"id\":1}"));
            sink.record(evidence("{\"id\":2}"));
        }, "biz-thread");
        worker.start();
        worker.join();

        Path snapshot = sink.merge();
        JsonNode array = MAPPER.readTree(Files.readString(snapshot, StandardCharsets.UTF_8));
        assertThat(array.isArray()).isTrue();
        assertThat(array.size()).isEqualTo(2);
        assertThat(sink.recordedCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("合并可重复调用：第二次合并不把已有快照清空")
    void mergeIsRepeatable() throws IOException {
        sink.record(evidence("{\"id\":1}"));

        Path first = sink.merge();
        Path second = sink.merge();

        JsonNode firstJson = MAPPER.readTree(Files.readString(first, StandardCharsets.UTF_8));
        JsonNode secondJson = MAPPER.readTree(Files.readString(second, StandardCharsets.UTF_8));
        assertThat(secondJson.isArray()).isTrue();
        assertThat(secondJson.size()).isEqualTo(1);
        assertThat(secondJson).isEqualTo(firstJson);
    }

    @Test
    @DisplayName("merge → record → merge：旧快照保留，新记录追加，快照与计数一致")
    void mergeThenRecordThenMergeKeepsAllRecords() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        Path first = sink.merge();
        JsonNode firstJson = MAPPER.readTree(Files.readString(first, StandardCharsets.UTF_8));

        sink.record(evidence("{\"id\":2}"));
        Path second = sink.merge();
        JsonNode secondJson = MAPPER.readTree(Files.readString(second, StandardCharsets.UTF_8));
        assertThat(secondJson).hasSize(2);
        assertThat(secondJson.get(0)).isEqualTo(firstJson.get(0));
        assertThat(secondJson.get(1).path("response").path("body").path("sha256").asText())
                .isNotEqualTo(firstJson.get(0).path("response").path("body").path("sha256").asText());

        assertThat(sink.recordedCount()).isEqualTo(2);
        JsonNode meta = MAPPER.readTree(Files.readString(sink.roleDir().resolve("meta.json"),
                StandardCharsets.UTF_8));
        JsonNode run = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8));
        assertThat(meta.path("records").asLong()).isEqualTo(secondJson.size());
        assertThat(run.path("run").path("records").asLong()).isEqualTo(secondJson.size());
        assertThat(sink.recordedCount()).isEqualTo(secondJson.size());
    }

    @Test
    @DisplayName("迁移开关晚开：开关打开前发生的 run/case 仍进入 run.json")
    void lateEnabledMigrationRecoversEarlierBusMetadata() throws Exception {
        String previousEnabled = System.getProperty("api.compare.target.base-uri");
        ReportBus previousBus = ReportBus.installed();
        System.clearProperty("api.compare.target.base-uri");
        ReportBus bus = new ReportBus(PwReportsConfig.builder().build());
        try {
            ReportBus.installDefault(bus);
            bus.startRun();
            bus.startCase("late-case", "late-feature", "late scenario", List.of());
            System.setProperty("api.compare.target.base-uri", "https://target.example");

            sink.record(evidence("{\"id\":1}").toBuilder().caseId("late-case").build());
            sink.merge();

            JsonNode doc = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                    StandardCharsets.UTF_8));
            assertThat(doc.path("run").path("caseSource").asText()).isEqualTo("REPORT_BUS");
            assertThat(doc.path("cases")).hasSize(1);
            assertThat(doc.path("cases").get(0).path("feature").asText()).isEqualTo("late-feature");
            assertThat(doc.path("cases").get(0).path("scenario").asText()).isEqualTo("late scenario");
        } finally {
            bus.finishRun();
            ReportBus.installDefault(previousBus);
            if (previousEnabled == null) {
                System.clearProperty("api.compare.target.base-uri");
            } else {
                System.setProperty("api.compare.target.base-uri", previousEnabled);
            }
        }
    }

    @Test
    @DisplayName("崩溃窗口：snapshot 已覆盖但 part 未删时再次 merge 不重复追加")
    void mergeWithResidualPartsIsIdempotent() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        sink.record(evidence("{\"id\":2}"));
        ArrayNode staged = MAPPER.createArrayNode();
        try (Stream<Path> stream = Files.list(sink.roleDir())) {
            for (Path part : stream.filter(p -> p.getFileName().toString().startsWith("snapshot.part-"))
                    .toList()) {
                for (String line : Files.readAllLines(part, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        staged.add(MAPPER.readTree(line));
                    }
                }
            }
        }
        Files.writeString(sink.roleDir().resolve("snapshot.json"), staged.toString(), StandardCharsets.UTF_8);

        Path merged = sink.merge();
        JsonNode array = MAPPER.readTree(Files.readString(merged, StandardCharsets.UTF_8));
        assertThat(array).hasSize(2);
        assertThat(sink.recordedCount()).isEqualTo(2);
        JsonNode meta = MAPPER.readTree(Files.readString(sink.roleDir().resolve("meta.json"),
                StandardCharsets.UTF_8));
        assertThat(meta.path("records").asLong()).isEqualTo(2);
    }

    @Test
    @DisplayName("崩溃半行：part 末尾截断 JSON 被跳过并计入 captureError，不再整批失败")
    void mergeSkipsTruncatedTrailingPartLine() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        Path part = firstPart();
        String complete = Files.readString(part, StandardCharsets.UTF_8);
        Files.writeString(part, complete
                + "{\"runId\":\"" + runId + "\",\"order\":2,\"caseId\":\"deposit\"",
                StandardCharsets.UTF_8);

        Path merged = sink.merge();
        JsonNode array = MAPPER.readTree(Files.readString(merged, StandardCharsets.UTF_8));
        assertThat(array).hasSize(1);
        assertThat(sink.recordedCount()).isEqualTo(1);
        assertThat(sink.captureErrorCount()).isEqualTo(1);

        JsonNode meta = MAPPER.readTree(Files.readString(sink.roleDir().resolve("meta.json"),
                StandardCharsets.UTF_8));
        JsonNode run = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8));
        assertThat(meta.path("captureError").asLong()).isEqualTo(1);
        assertThat(run.path("run").path("captureError").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("崩溃半行截在多字节 UTF-8 字符中间：跳过尾行并计入 captureError")
    void mergeSkipsTruncatedMultibyteUtf8Tail() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        Path part = firstPart();
        String complete = Files.readString(part, StandardCharsets.UTF_8);
        byte[] truncated = (complete + "{\"runId\":\"" + runId + "\",\"caseId\":\"中文\"")
                .getBytes(StandardCharsets.UTF_8);
        // 砍掉“文”的最后一个字节，模拟强杀在 multibyte 字符中间截断
        Files.write(part, Arrays.copyOf(truncated, truncated.length - 1));

        Path merged = sink.merge();
        JsonNode array = MAPPER.readTree(Files.readString(merged, StandardCharsets.UTF_8));
        assertThat(array).hasSize(1);
        assertThat(sink.captureErrorCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("captureError 跨 sink 实例/merge 继承，不被后续 merge 覆盖为 0")
    void captureErrorIsInheritedAcrossSinkInstances() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        Path part = firstPart();
        String complete = Files.readString(part, StandardCharsets.UTF_8);
        Files.writeString(part, complete
                + "{\"runId\":\"" + runId + "\",\"order\":2,\"caseId\":\"deposit\"",
                StandardCharsets.UTF_8);
        sink.merge();
        assertThat(sink.captureErrorCount()).isEqualTo(1);

        // 模拟新 JVM / 新 sink 实例：内存计数从 0 开始，但 meta.json 仍有历史缺口
        sink.resetForTest();
        sink.useRunIdForTest(runId);
        sink.merge();

        JsonNode meta = MAPPER.readTree(Files.readString(sink.roleDir().resolve("meta.json"),
                StandardCharsets.UTF_8));
        JsonNode run = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8));
        assertThat(meta.path("captureError").asLong()).isEqualTo(1);
        assertThat(run.path("run").path("captureError").asLong()).isEqualTo(1);
        assertThat(sink.captureErrorCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("part 中间行损坏仍直接失败，不把真实损坏当成崩溃半行吞掉")
    void mergeStillFailsOnCorruptMiddleLine() throws IOException {
        sink.record(evidence("{\"id\":1}"));
        sink.record(evidence("{\"id\":2}"));
        Path part = firstPart();
        List<String> lines = Files.readAllLines(part, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .toList();
        assertThat(lines).hasSize(2);
        Files.writeString(part, lines.get(0) + "\n"
                + "{\"runId\":\"" + runId + "\",\"order\":2,\"case\"\n"
                + lines.get(1) + "\n", StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> sink.merge());
    }

    @Test
    @DisplayName("写入线程 + shutdown 合并并发：所有记录最终进入快照，不因锁外关闭丢失")
    void concurrentWriterAndShutdownMergeKeepsAllRecords() throws Exception {
        sink.tuneForTest(32, 200, null);
        int total = 40;
        CountDownLatch started = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            started.countDown();
            for (int i = 0; i < total; i++) {
                sink.record(evidence("{\"id\":" + i + "}"));
            }
        }, "concurrent-writer");
        writer.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        // 与 JVM 退出钩子走同一入口：关闭分片必须在 merge 的锁内完成
        sink.mergeQuietly();
        writer.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(writer.isAlive()).isFalse();

        JsonNode array = MAPPER.readTree(Files.readString(sink.merge(), StandardCharsets.UTF_8));
        assertThat(array).hasSize(total);
        assertThat(sink.recordedCount()).isEqualTo(total);
        assertThat(sink.captureErrorCount()).isZero();
    }

    @Test
    @DisplayName("run.json：混合范式/引擎写 MIXED，不取首个值")
    void runDocumentMarksMixedParadigmAtRunLevel() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("case-tdd", "feature", "TDD scenario",
                CaseKind.TDD, "JUNIT5"));
        listener.accept(new CaseStartedEvent("case-bdd", "feature", "BDD scenario",
                CaseKind.BDD, "CUCUMBER"));
        installRunListener(listener);

        sink.record(evidence("{\"id\":1}"));
        sink.merge();

        JsonNode run = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("run");
        assertThat(run.path("caseKind").asText()).isEqualTo("MIXED");
        assertThat(run.path("caseEngine").asText()).isEqualTo("MIXED");
        assertThat(run.path("caseSource").asText()).isEqualTo("REPORT_BUS");
    }

    @Test
    @DisplayName("证据 caseId 与带后缀 outcomeId 不一致时，run.json 仍按 canonical 找回元数据")
    void runDocumentResolvesCanonicalCaseIdWithSuffixedOutcome() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("deposit-happy-path-2", "deposit", "happy path",
                CaseKind.TDD, "JUNIT5", "deposit-happy-path"));
        installRunListener(listener);

        sink.record(evidence("{\"id\":1}"));
        sink.merge();

        JsonNode doc = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8));
        JsonNode c = doc.path("cases").get(0);
        assertThat(c.path("caseId").asText()).isEqualTo("deposit-happy-path");
        assertThat(c.path("outcomeId").asText()).isEqualTo("deposit-happy-path-2");
        assertThat(c.path("feature").asText()).isEqualTo("deposit");
        assertThat(c.path("scenario").asText()).isEqualTo("happy path");
    }

    @Test
    @DisplayName("无 API 证据的真实用例也要进 run.json，避免漏报失败 / 跳过")
    void runDocumentIncludesCasesWithoutApiEvidence() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("assert-only", "deposit", "assert only",
                CaseKind.TDD, "JUNIT5"));
        TestOutcome outcome = new TestOutcome();
        outcome.setOutcomeId("assert-only");
        outcome.setName("assert only");
        outcome.setResult(TestResult.FAILURE);
        listener.accept(new CaseFinishedEvent(outcome));
        installRunListener(listener);

        sink.merge();

        JsonNode cases = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("cases");
        assertThat(cases).hasSize(1);
        assertThat(cases.get(0).path("caseId").asText()).isEqualTo("assert-only");
        assertThat(cases.get(0).path("logicalCaseKey").asText()).isEqualTo("TDD|deposit|assert only");
        assertThat(cases.get(0).path("status").asText()).isEqualTo("FAILURE");
        assertThat(cases.get(0).path("records").asInt()).isZero();
        assertThat(cases.get(0).path("statusSource").asText()).isEqualTo("REPORT_BUS");
    }

    @Test
    @DisplayName("快照记录携带 logicalCaseKey：跨轮配对不再依赖带时间戳的 caseId")
    void snapshotRecordCarriesLogicalCaseKey() throws IOException {
        sink.record(evidence("{\"id\":1}"));

        JsonNode doc = MAPPER.readTree(Files.readString(sink.merge(), StandardCharsets.UTF_8));

        assertThat(doc.get(0).path("caseId").asText()).isEqualTo("deposit-happy-path");
        assertThat(doc.get(0).path("logicalCaseKey").asText())
                .isEqualTo("TDD|DepositTest|happyPath|");
    }

    @Test
    @DisplayName("run.json（schema 3.0）：run 头 + cases 聚合，记录数与运行级元信息一致")
    void runDocumentCarriesRunAndCases() throws IOException {
        ReportBus previous = ReportBus.installed();
        ReportBus.installDefault(null);
        try {
            sink.record(evidence("{\"id\":1}"));
            sink.record(evidence("{\"id\":2}"));
            sink.merge();

            JsonNode doc = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"), StandardCharsets.UTF_8));
            assertThat(doc.path("schemaVersion").asText()).isEqualTo("3.0");
            JsonNode run = doc.path("run");
            assertThat(run.path("runId").asText()).isEqualTo(runId);
            assertThat(run.path("role").asText()).isEqualTo("BASELINE");
            assertThat(run.path("host").asText()).isEqualTo("http://legacy.example.com");
            assertThat(run.path("records").asLong()).isEqualTo(2);
            assertThat(run.path("captureError").asLong()).isZero();
            assertThat(run.path("caseSource").asText()).isEqualTo("EVIDENCE");

            JsonNode cases = doc.path("cases");
            assertThat(cases.isArray()).isTrue();
            assertThat(cases.size()).isEqualTo(1);
            assertThat(cases.get(0).path("caseId").asText()).isEqualTo("deposit-happy-path");
            assertThat(cases.get(0).path("records").asInt()).isEqualTo(2);
        } finally {
            ReportBus.installDefault(previous);
        }
    }

    @Test
    @DisplayName("run.json：无 case meta 时 4xx 不推断失败，只有传输异常才推断 FAILED")
    void runDocumentInfersCaseStatusFromTransportOnly() throws IOException {
        sink.record(evidence("{\"id\":1}").toBuilder().responseCode(404).status("Not Found").build());
        sink.merge();

        JsonNode c = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("cases").get(0);
        assertThat(c.path("status").asText()).isEqualTo("PASSED");
        assertThat(c.path("statusSource").asText()).isEqualTo("EVIDENCE");
        assertThat(c.path("statusInferred").asBoolean()).isTrue();

        sink.record(evidence("{\"id\":2}").toBuilder().caseId("transport-failed")
                .responseCode(0).status("FAILED").captureError("connection timeout").build());
        sink.merge();
        JsonNode failed = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("cases").get(1);
        assertThat(failed.path("caseId").asText()).isEqualTo("transport-failed");
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("statusInferred").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("run.json：真实用例状态优先于 HTTP 状态码，且不带推断标记")
    void runDocumentPrefersRealCaseStatusOverHttpCode() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("deposit-happy-path", "deposit", "negative case",
                CaseKind.TDD, "JUNIT5"));
        TestOutcome outcome = new TestOutcome();
        outcome.setOutcomeId("deposit-happy-path");
        outcome.setName("negative case");
        outcome.setResult(TestResult.SUCCESS);
        listener.accept(new CaseFinishedEvent(outcome));
        installRunListener(listener);

        sink.record(evidence("{\"id\":1}").toBuilder().responseCode(500)
                .status("Internal Server Error").build());
        sink.merge();

        JsonNode c = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("cases").get(0);
        assertThat(c.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(c.path("statusSource").asText()).isEqualTo("REPORT_BUS");
        assertThat(c.path("statusInferred").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("run.json：失败用例的脱敏堆栈进入 failureStack，供 Blocked 报告的失败栈展示")
    void runDocumentCarriesFailureStack() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("deposit-happy-path", "deposit", "negative case",
                CaseKind.TDD, "JUNIT5"));
        TestOutcome outcome = new TestOutcome();
        outcome.setOutcomeId("deposit-happy-path");
        outcome.setName("negative case");
        outcome.setResult(TestResult.FAILURE);
        outcome.setTestFailureSummary("java.lang.AssertionError: Response status code mismatch\n"
                + "\tat BaseStep.verifyResponseStatusCode(BaseStep.java:95)");
        listener.accept(new CaseFinishedEvent(outcome));
        installRunListener(listener);

        sink.record(evidence("{\"id\":1}"));
        sink.merge();

        JsonNode c = MAPPER.readTree(Files.readString(sink.roleDir().resolve("run.json"),
                StandardCharsets.UTF_8)).path("cases").get(0);
        assertThat(c.path("failureStack").asText())
                .contains("AssertionError")
                .contains("BaseStep.verifyResponseStatusCode");
    }

    @Test
    @DisplayName("目录形态：<pw.report.output>/migration/<moduleKey>/<runId>/<role>/")
    void directoryLayout() {
        sink.record(evidence("{\"id\":1}"));
        Path roleDir = sink.roleDir();
        Path runDir = outputRoot.resolve("migration").resolve("root").resolve(runId);
        assertThat(runDir).isDirectory();
        assertThat(roleDir).isEqualTo(runDir.resolve("baseline"));
    }

    @Test
    @DisplayName("正文超限只标记 bodyOverLimit，不做截断")
    void overLimitIsFlaggedNotTruncated() throws IOException {
        sink.tuneForTest(32, 1, 64);
        String big = "amount mismatch detected on order detail line ".repeat(20);
        sink.record(evidence(big));

        JsonNode record = MAPPER.readTree(Files.readString(firstPart(), StandardCharsets.UTF_8).trim());
        assertThat(record.path("bodyOverLimit").asBoolean()).isTrue();
        assertThat(record.path("response").path("body").path("bytes").asLong()).isEqualTo(big.length());
    }

    @Test
    @DisplayName("null 证据被忽略；采集异常只累加 captureError，不抛出")
    void nullEvidenceIsIgnored() {
        sink.record(null);
        assertThat(sink.recordedCount()).isZero();
        assertThat(sink.captureErrorCount()).isZero();
    }

    private void installRunListener(MigrationRunListener listener) throws Exception {
        Field field = MigrationEvidenceSink.class.getDeclaredField("runListener");
        field.setAccessible(true);
        field.set(sink, listener);
    }

    private Path firstPart() throws IOException {
        try (Stream<Path> stream = Files.list(sink.roleDir())) {
            return stream.filter(p -> p.getFileName().toString().startsWith("snapshot.part-"))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("no part file written"));
        }
    }
}
