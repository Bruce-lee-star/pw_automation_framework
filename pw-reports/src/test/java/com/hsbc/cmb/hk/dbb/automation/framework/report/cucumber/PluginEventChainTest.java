package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteAssertionVerdict;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBusLifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.JsonWriter;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;
import io.cucumber.plugin.event.Argument;
import io.cucumber.plugin.event.EventPublisher;
import io.cucumber.plugin.event.HookTestStep;
import io.cucumber.plugin.event.HookType;
import io.cucumber.plugin.event.PickleStepTestStep;
import io.cucumber.plugin.event.Result;
import io.cucumber.plugin.event.Status;
import io.cucumber.plugin.event.Step;
import io.cucumber.plugin.event.StepArgument;
import io.cucumber.plugin.event.TestCase;
import io.cucumber.plugin.event.TestCaseFinished;
import io.cucumber.plugin.event.TestCaseStarted;
import io.cucumber.plugin.event.TestRunFinished;
import io.cucumber.plugin.event.TestRunStarted;
import io.cucumber.plugin.event.TestStepFinished;
import io.cucumber.plugin.event.TestStepStarted;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PwReportPlugin} 事件链端到端门禁——模块<b>唯一的对外入口</b>此前零覆盖。
 *
 * <p>此前只有 {@code StatusMapper} / {@code OutcomeIdFactory} 两个纯函数被测，事件
 * 装配路径（hook 过滤、@Before/@After 失败分流、步骤栈 push/pop、AMBIGUOUS 附注）
 * 从未被验证。本类用 fake {@link EventPublisher} 派发<b>真实</b> cucumber 事件对象
 * （签名按 cucumber-plugin 7.34.9 实际接口实现），断言落盘产物形状。</p>
 */
class PluginEventChainTest {

    @TempDir
    Path dir;

    /** 收集到的处理器，按事件类型索引（只装本测试注册过的 6 个类型）。 */
    private final Map<Class<?>, List<Consumer<Object>>> handlers = new HashMap<>();

    private ReportBus previousBus;
    private PwReportPlugin plugin;

    /** 当前用例：TestStep 事件必须携带与 TestCaseStarted 同一个 TestCase 实例。 */
    private TestCase lastCase;

    private final List<CaseStartedEvent> caseStartedEvents = new ArrayList<>();

    @BeforeEach
    void setUp() {
        LifecycleRunDispatcher.resetForTest();
        ReportBusLifecycleRunSink.resetForTest();
        previousBus = ReportBus.getDefault();
        ReportBus.installDefault(new ReportBus(PwReportsConfig.builder().outputDir(dir).build()));
        ReportBus.getDefault().registerSink(new ReportSink() {
            @Override
            public String name() {
                return "plugin-event-chain-test";
            }

            @Override
            public void accept(com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportEvent event) {
                if (event instanceof CaseStartedEvent started) {
                    caseStartedEvents.add(started);
                }
            }
        });
        plugin = new PwReportPlugin();
        plugin.setEventPublisher(new CollectingPublisher());
    }

    @AfterEach
    void tearDown() {
        LifecycleRunDispatcher.resetForTest();
        ReportBusLifecycleRunSink.resetForTest();
        ReportBus.installDefault(previousBus);
        RouteAssertionVerdict.clear();
    }

    // ------------------------------------------------------------ event plumbing

    @SuppressWarnings("unchecked")
    private <T> void fire(T event) {
        List<Consumer<Object>> list = handlers.get(event.getClass());
        assertThat(list).as("插件未注册 " + event.getClass().getSimpleName() + " 处理器").isNotNull();
        for (Consumer<Object> c : list) {
            c.accept(event);
        }
    }

    private void startRun() {
        fire(new TestRunStarted(Instant.now()));
    }

    private void finishRun() {
        fire(new TestRunFinished(Instant.now()));
    }

    private void startCase(String uri, int line, String name, List<String> tags) {
        lastCase = testCase(uri, line, name, tags);
        fire(new TestCaseStarted(Instant.now(), lastCase));
    }

    private void startOutlineCase(int line, String name) {
        lastCase = testCase("file:features/o.feature", line, name, List.of(), "Scenario Outline");
        fire(new TestCaseStarted(Instant.now(), lastCase));
    }

    private void startStep(String keyword, String text, int line) {
        fire(new TestStepStarted(Instant.now(), lastCase, pickleStep(keyword, text, line)));
    }

    private void finishStep(String keyword, String text, int line, Status status, Throwable error) {
        fire(new TestStepFinished(Instant.now(), lastCase, pickleStep(keyword, text, line),
                new Result(status, Duration.ofMillis(1), error)));
    }

    private void finishHook(HookType type, Status status, Throwable error) {
        fire(new TestStepFinished(Instant.now(), lastCase, hookStep(type),
                new Result(status, Duration.ofMillis(1), error)));
    }

    private void finishCase(Status status, Throwable error, long ms) {
        fire(new TestCaseFinished(Instant.now(), lastCase,
                new Result(status, Duration.ofMillis(ms), error)));
    }

    /** 收集处理器；未注册类型不派发（与真实 EventBus 的「谁注册谁收到」一致）。 */
    private final class CollectingPublisher implements EventPublisher {

        @Override
        public <T> void registerHandlerFor(Class<T> eventType,
                io.cucumber.plugin.event.EventHandler<T> handler) {
            handlers.computeIfAbsent((Class<?>) eventType, k -> new ArrayList<>())
                    .add(o -> handler.receive((T) o));
        }

        @Override
        public <T> void removeHandlerFor(Class<T> eventType,
                io.cucumber.plugin.event.EventHandler<T> handler) {
            // 无操作：本类只做一次性派发
        }
    }

    @Test
    @DisplayName("runFinished 重置开跑时绑定的总线，而非运行期替换后的默认总线")
    void runFinishedResetsBoundBusSource() {
        ReportBus started = ReportBus.getDefault();
        startRun();
        assertThat(started.getSource()).isEqualTo(ReportBus.ReportSource.CUCUMBER);

        ReportBus replacement = new ReportBus(PwReportsConfig.builder().outputDir(dir).build());
        ReportBus.installDefault(replacement);

        finishRun();

        assertThat(started.getSource()).isEqualTo(ReportBus.ReportSource.GENERIC);
    }

    @Test
    @DisplayName("Scenario Outline 行号取 example 稳定行位置，二次 run 不累计")
    void outlineRowNumberUsesStableLineAndResetsOnRunStarted() {
        ReportBus bus = ReportBus.getDefault();
        startRun();
        startOutlineCase(12, "Outline");
        finishCase(Status.PASSED, null, 1);
        startOutlineCase(20, "Outline");
        finishCase(Status.PASSED, null, 1);
        finishRun();

        // 同一总线第二次 startRun 即 Failsafe rerun：首轮行号保留，重跑按稳定行号覆盖。
        startRun();
        startOutlineCase(12, "Outline second round");
        finishCase(Status.PASSED, null, 1);
        finishRun();

        assertThat(bus.outcomeSnapshots()).extracting(TestOutcome::getExampleRowNumber)
                .containsExactly(12, 20, 12);
    }

    // ------------------------------------------------------------------ fixtures
    // 以下签名按 cucumber-plugin 7.34.9 的 javap 实证实现，不凭记忆。

    private static TestCase testCase(String uri, int line, String name, List<String> tags) {
        return testCase(uri, line, name, tags, "Scenario");
    }

    private static TestCase testCase(String uri, int line, String name, List<String> tags,
                                     String keyword) {
        return new TestCase() {
            @Override
            public Integer getLine() {
                return line;
            }

            @Override
            public io.cucumber.plugin.event.Location getLocation() {
                return new io.cucumber.plugin.event.Location(line, 0);
            }

            @Override
            public String getKeyword() {
                return keyword;
            }

            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getScenarioDesignation() {
                return name;
            }

            @Override
            public List<String> getTags() {
                return tags;
            }

            @Override
            public List<io.cucumber.plugin.event.TestStep> getTestSteps() {
                return List.of();
            }

            @Override
            public URI getUri() {
                return URI.create(uri);
            }

            @Override
            public UUID getId() {
                return UUID.nameUUIDFromBytes((uri + line + name).getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    private static Step gherkin(String keyword, String text, int line) {
        return new Step() {
            @Override
            public StepArgument getArgument() {
                return null;
            }

            @Override
            public String getKeyword() {
                return keyword;
            }

            @Override
            public String getText() {
                return text;
            }

            @Override
            public int getLine() {
                return line;
            }

            @Override
            public io.cucumber.plugin.event.Location getLocation() {
                return new io.cucumber.plugin.event.Location(line, 0);
            }
        };
    }

    private static PickleStepTestStep pickleStep(String keyword, String text, int line) {
        return new PickleStepTestStep() {
            @Override
            public String getPattern() {
                return text;
            }

            @Override
            public Step getStep() {
                return gherkin(keyword, text, line);
            }

            @Override
            public List<Argument> getDefinitionArgument() {
                return List.of();
            }

            @Override
            public StepArgument getStepArgument() {
                return null;
            }

            @Override
            public int getStepLine() {
                return line;
            }

            @Override
            public URI getUri() {
                return URI.create("file:features/x.feature");
            }

            @Override
            public String getStepText() {
                return text;
            }

            @Override
            public String getCodeLocation() {
                return "Steps.java:10";
            }

            @Override
            public UUID getId() {
                return UUID.nameUUIDFromBytes((text + line).getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    private static HookTestStep hookStep(HookType type) {
        return new HookTestStep() {
            @Override
            public HookType getHookType() {
                return type;
            }

            @Override
            public String getCodeLocation() {
                return "Hooks.java:1";
            }

            @Override
            public UUID getId() {
                return UUID.nameUUIDFromBytes(type.name().getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    private TestOutcome read(String caseName) throws Exception {
        try (var directories = Files.list(dir)) {
            for (Path caseDir : directories.filter(Files::isDirectory).toList()) {
                Path report = caseDir.resolve(caseDir.getFileName() + ".json");
                if (Files.exists(report)) {
                    TestOutcome outcome = JsonWriter.mapper().readValue(report.toFile(), TestOutcome.class);
                    if (caseName.equals(outcome.getName())) {
                        return outcome;
                    }
                }
            }
        }
        throw new AssertionError("Missing case report for " + caseName);
    }

    // --------------------------------------------------------------------- tests

    @Test
    @DisplayName("晚到 MONITOR 断言失败：Runner 在 JUnit 层判红，报告必须同步标 FAILURE")
    void lateMonitorFailureIsReflectedInReport() throws Exception {
        RouteAssertionVerdict.clear();
        startRun();
        startCase("file:features/api.feature", 31, "late monitor failure", List.of());
        startStep("When ", "last step has no framework operation", 32);
        finishStep("When ", "last step has no framework operation", 32, Status.PASSED, null);

        // Cucumber 已按 PASSED 构造 Result（不可变），框架在场景收尾才 drain 到失败并登记判决。
        RouteAssertionVerdict.record("[status=500, expect=200] POST /api/x (pattern=api/x)");
        finishCase(Status.PASSED, null, 3);
        finishRun();

        TestOutcome o = read("late monitor failure");
        assertThat(o.getResult()).as("case 判红后报告不得仍显示 SUCCESS").isEqualTo(TestResult.FAILURE);
        assertThat(o.getTestFailureCause()).as("必须留下 MONITOR 断言失败根因").isNotNull();
        assertThat(o.getTestFailureCause().getMessage()).contains("api/x");
    }

    @Test
    @DisplayName("无晚到判决时 PASSED 仍为 SUCCESS（不误判、不跨用例串味）")
    void passedCaseStaysSuccessWithoutVerdict() throws Exception {
        RouteAssertionVerdict.clear();
        startRun();
        startCase("file:features/api.feature", 41, "clean case", List.of());
        finishCase(Status.PASSED, null, 2);
        finishRun();

        assertThat(read("clean case").getResult()).isEqualTo(TestResult.SUCCESS);
    }

    @Test
    @DisplayName("完整 run -> 场景 -> 步骤：产物形状正确（步骤树、keyword 前缀、行号、tag、duration）")
    void fullRunProducesOutcome() throws Exception {
        startRun();
        startCase("file:features/login.feature", 12, "user logs in", List.of("@smoke", "@auth"));

        startStep("Given ", "a valid user", 13);
        finishStep("Given ", "a valid user", 13, Status.PASSED, null);
        startStep("When ", "he submits the form", 14);
        finishStep("When ", "he submits the form", 14, Status.PASSED, null);

        finishCase(Status.PASSED, null, 130);
        finishRun();

        TestOutcome o = read("user logs in");
        assertThat(o.getResult()).isEqualTo(TestResult.SUCCESS);
        assertThat(o.getDuration()).isEqualTo(130);
        assertThat(o.getTags()).containsExactly("@smoke", "@auth");
        assertThat(o.getUserStory().getStoryName()).as("稳定分组键仍是不带后缀的 basename").isEqualTo("login");
        assertThat(o.getUserStory().getDisplayName()).as("展示名是含 .feature 的文件名").isEqualTo("login.feature");
        assertThat(o.getUserStory().getPath()).isEqualTo("file:features/login.feature");

        List<TestStep> steps = o.getTestSteps();
        assertThat(steps).hasSize(2);
        assertThat(steps.get(0).getDescription()).isEqualTo("Given a valid user");
        assertThat(steps.get(0).getResult()).isEqualTo(TestResult.SUCCESS);
        assertThat(steps.get(0).getLineNumber()).as("gherkin 行号").isEqualTo(13);
        assertThat(steps.get(0).getStepId()).isNotBlank();
        assertThat(steps.get(1).getDescription()).isEqualTo("When he submits the form");
        assertThat(steps.get(1).getLineNumber()).isEqualTo(14);
    }

    @Test
    @DisplayName("BDD 事件声明 kind=BDD / engine=CUCUMBER，caseId 生成规则保持不变")
    void bddCaseDeclaresL2Kind() throws Exception {
        startRun();
        startCase("file:features/login.feature", 12, "l2 bdd case", List.of("@smoke"));
        finishCase(Status.PASSED, null, 1);
        finishRun();

        assertThat(caseStartedEvents).hasSize(1);
        CaseStartedEvent event = caseStartedEvents.get(0);
        assertThat(event.kind()).isEqualTo(CaseKind.BDD);
        assertThat(event.engine()).isEqualTo("CUCUMBER");
        assertThat(event.outcomeId()).matches("\\d{8}-\\d{6}-[0-9a-f]{64}");
        assertThat(event.feature()).isEqualTo("login");
        assertThat(event.scenario()).isEqualTo("l2 bdd case");
        assertThat(read("l2 bdd case").getResult()).isEqualTo(TestResult.SUCCESS);
    }

    @Test
    @DisplayName("hook 不入步骤树（hook 步骤的 started/finished 被忽略）")
    void hookIsExcludedFromStepTree() throws Exception {
        startRun();
        startCase("file:features/login.feature", 3, "with hooks", List.of());

        // Before hook 成功 → 既不入树也不产生任何记录
        fire(new TestStepStarted(Instant.now(), lastCase, hookStep(HookType.BEFORE)));
        finishHook(HookType.BEFORE, Status.PASSED, null);

        startStep("Given ", "a precondition", 5);
        finishStep("Given ", "a precondition", 5, Status.PASSED, null);

        finishCase(Status.PASSED, null, 6);
        finishRun();

        TestOutcome o = read("with hooks");
        assertThat(o.getTestSteps()).as("只有 pickle 步骤").hasSize(1);
        assertThat(o.getTestSteps().get(0).getDescription()).isEqualTo("Given a precondition");
    }

    @Test
    @DisplayName("@Before 失败 -> 用例级根因（result=FAILURE + cause），不进步骤树")
    void beforeHookFailureBecomesCaseRootCause() throws Exception {
        startRun();
        startCase("file:features/login.feature", 7, "before fails", List.of());
        finishHook(HookType.BEFORE, Status.FAILED, new IllegalStateException("browser not started"));
        finishCase(Status.FAILED, new IllegalStateException("browser not started"), 1);
        finishRun();

        TestOutcome o = read("before fails");
        assertThat(o.getResult()).isEqualTo(TestResult.FAILURE);
        assertThat(o.getTestFailureCause()).as("@Before 失败必须留下用例级根因").isNotNull();
        assertThat(o.getTestFailureCause().getMessage()).contains("browser not started");
    }

    @Test
    @DisplayName("@After 失败 -> 用例级 warning 证据，但不覆盖用例结论")
    void afterHookFailureBecomesWarningNotFailure() throws Exception {
        startRun();
        startCase("file:features/login.feature", 9, "after fails", List.of());
        startStep("Given ", "ok step", 10);
        finishStep("Given ", "ok step", 10, Status.PASSED, null);
        finishHook(HookType.AFTER, Status.FAILED, new IllegalStateException("teardown blew up"));
        // 场景本身 PASSED：@After 失败不得把结论翻成 FAILURE
        finishCase(Status.PASSED, null, 6);
        finishRun();

        TestOutcome o = read("after fails");
        assertThat(o.getResult()).isEqualTo(TestResult.SUCCESS);
        assertThat(o.getEvidence()).as("@After 失败降级为用例级 warning 证据").anyMatch(l -> l.contains("WARNING") && l.contains("teardown blew up"));
    }

    @Test
    @DisplayName("AMBIGUOUS 步骤 -> FAILURE + 步骤附注（不静默当 PASSED）")
    void ambiguousStepBecomesFailureWithNote() throws Exception {
        startRun();
        startCase("file:features/login.feature", 15, "ambiguous step", List.of());
        startStep("Given ", "a duplicated step", 16);
        finishStep("Given ", "a duplicated step", 16, Status.AMBIGUOUS, null);
        finishCase(Status.FAILED, null, 2);
        finishRun();

        TestOutcome o = read("ambiguous step");
        assertThat(o.getResult()).isEqualTo(TestResult.FAILURE);
        TestStep s = o.getTestSteps().get(0);
        assertThat(s.getResult()).isEqualTo(TestResult.FAILURE);
        assertThat(s.getEvidence()).anyMatch(line -> line.toLowerCase(java.util.Locale.ROOT).contains("ambiguous"));
    }

    @Test
    @DisplayName("SKIPPED 步骤入树并标 SKIPPED（前置失败后的跳过也要可见，只排除 UNUSED）")
    void skippedStepIsRecorded() throws Exception {
        startRun();
        startCase("file:features/login.feature", 20, "skipped step", List.of());
        startStep("Given ", "a skipped precondition", 21);
        finishStep("Given ", "a skipped precondition", 21, Status.SKIPPED, null);
        finishCase(Status.SKIPPED, null, 0);
        finishRun();

        TestOutcome o = read("skipped step");
        assertThat(o.getResult()).isEqualTo(TestResult.SKIPPED);
        assertThat(o.getTestSteps()).as("跳过也要可见，否则报告看不出为何没跑").hasSize(1);
        assertThat(o.getTestSteps().get(0).getResult()).isEqualTo(TestResult.SKIPPED);
    }

    @Test
    @DisplayName("UNUSED 步骤：句柄必须被收尾（不留 result=null 幽灵步、不泄漏 current 上下文）")
    void unusedStepHandleIsStillClosed() throws Exception {
        startRun();
        startCase("file:features/login.feature", 22, "unused step", List.of());
        startStep("Given ", "an undefined precondition", 23);
        finishStep("Given ", "an undefined precondition", 23, Status.UNUSED, null);

        // 关键：UNUSED 之后紧跟一个正常步骤，若 current 上下文未回落，它会被挂到死步骤下
        startStep("When ", "the flow continues", 24);
        finishStep("When ", "the flow continues", 24, Status.PASSED, null);
        finishCase(Status.PASSED, null, 1);
        finishRun();

        TestOutcome o = read("unused step");
        assertThat(o.getResult()).isEqualTo(TestResult.SUCCESS);
        assertThat(o.getTestSteps()).hasSize(2);
        assertThat(o.getTestSteps().get(1).getResult())
                .as("后续步骤必须正常收尾，不能是幽灵/嵌套错位").isEqualTo(TestResult.SUCCESS);
    }

    @Test
    @DisplayName("步骤失败 -> 步骤 FAILURE + 用例 FAILURE + 根因消息")
    void failedStepPropagatesFailure() throws Exception {
        startRun();
        startCase("file:features/login.feature", 30, "bad step", List.of());
        startStep("Then ", "the balance matches", 31);
        finishStep("Then ", "the balance matches", 31, Status.FAILED,
                new AssertionError("expected 100 but was 80"));
        finishCase(Status.FAILED, new AssertionError("expected 100 but was 80"), 5);
        finishRun();

        TestOutcome o = read("bad step");
        assertThat(o.getResult()).isEqualTo(TestResult.FAILURE);
        assertThat(o.getTestFailureCause()).isNotNull();
        assertThat(o.getTestSteps().get(0).getResult()).isEqualTo(TestResult.FAILURE);
    }

    @Test
    @DisplayName("两场景连跑：句柄/stack 每场景重置，不串台")
    void twoCasesDoNotBleedState() throws Exception {
        startRun();

        startCase("file:features/a.feature", 5, "first case", List.of());
        startStep("Given ", "step one", 6);
        finishStep("Given ", "step one", 6, Status.PASSED, null);
        finishCase(Status.PASSED, null, 1);

        startCase("file:features/b.feature", 8, "second case", List.of());
        startStep("When ", "step two", 9);
        finishStep("When ", "step two", 9, Status.PASSED, null);
        finishCase(Status.PASSED, null, 2);

        finishRun();

        assertThat(read("first case").getTestSteps()).hasSize(1);
        assertThat(read("second case").getTestSteps()).hasSize(1);
        assertThat(read("first case").getUserStory().getDisplayName()).isEqualTo("a.feature");
        assertThat(read("second case").getUserStory().getDisplayName()).isEqualTo("b.feature");
    }

    @Test
    @DisplayName("同名同 line 场景 -> outcomeId 冲突后缀，产物不互相覆盖")
    void duplicateScenarioGetsSuffix() throws Exception {
        startRun();
        startCase("file:features/a.feature", 5, "same name", List.of());
        finishCase(Status.PASSED, null, 1);
        startCase("file:features/a.feature", 5, "same name", List.of());
        finishCase(Status.PASSED, null, 1);
        finishRun();

        assertThat(caseDirectoriesFor("same name")).hasSize(2);
    }

    @Test
    @DisplayName("run 结束后 index.html 与 summary 均已落盘")
    void runFinishWritesIndexAndSummary() throws Exception {
        startRun();
        startCase("file:features/login.feature", 12, "indexed", List.of());
        finishCase(Status.PASSED, null, 4);
        finishRun();

        assertThat(dir.resolve("index.html")).exists();
        assertThat(dir.resolve("pw-summary.json")).exists();
        assertCaseReportExists("indexed", ".html");
    }

    @Test
    @DisplayName("finishRun 幂等：重复派发 TestRunFinished 不炸、不写坏产物")
    void runFinishedIsIdempotent() throws Exception {
        startRun();
        startCase("file:features/login.feature", 12, "twice", List.of());
        finishCase(Status.PASSED, null, 4);
        finishRun();
        finishRun();   // 某些 runner 下可能重复派发

        assertCaseReportExists("twice");
        assertThat(read("twice")).isNotNull();
    }

    private List<Path> caseDirectoriesFor(String caseName) throws Exception {
        List<Path> matches = new ArrayList<>();
        try (var directories = Files.list(dir)) {
            for (Path caseDir : directories.filter(Files::isDirectory).toList()) {
                Path report = caseDir.resolve(caseDir.getFileName() + ".json");
                if (Files.exists(report)
                        && caseName.equals(JsonWriter.mapper()
                                .readValue(report.toFile(), TestOutcome.class).getName())) {
                    matches.add(caseDir);
                }
            }
        }
        return matches;
    }

    private void assertCaseReportExists(String caseName) throws Exception {
        assertCaseReportExists(caseName, ".json");
    }

    private void assertCaseReportExists(String caseName, String extension) throws Exception {
        assertThat(caseDirectoriesFor(caseName)).anySatisfy(caseDir ->
                assertThat(caseDir.resolve(caseDir.getFileName() + extension)).exists());
    }
}
