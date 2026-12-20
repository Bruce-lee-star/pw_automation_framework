package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteAssertionVerdict;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBusLifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.StepHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import io.cucumber.plugin.ConcurrentEventListener;
import io.cucumber.plugin.event.EventPublisher;
import io.cucumber.plugin.event.HookTestStep;
import io.cucumber.plugin.event.HookType;
import io.cucumber.plugin.event.PickleStepTestStep;
import io.cucumber.plugin.event.Result;
import io.cucumber.plugin.event.Status;
import io.cucumber.plugin.event.DataTableArgument;
import io.cucumber.plugin.event.DocStringArgument;
import io.cucumber.plugin.event.Step;
import io.cucumber.plugin.event.StepArgument;
import io.cucumber.plugin.event.TestCase;
import io.cucumber.plugin.event.TestCaseFinished;
import io.cucumber.plugin.event.TestCaseStarted;
import io.cucumber.plugin.event.TestRunFinished;
import io.cucumber.plugin.event.TestRunStarted;
import io.cucumber.plugin.event.TestStep;
import io.cucumber.plugin.event.TestStepFinished;
import io.cucumber.plugin.event.TestStepStarted;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Cucumber 事件源——{@link ConcurrentEventListener}（为并行留门，R7）。
 *
 * <p>注册路径：
 * <ul>
 *   <li>JUnit Platform 引擎：classpath 根 {@code cucumber.plugin=…PwReportPlugin}
 *       或随 jar 的 {@code META-INF/services/io.cucumber.plugin.EventListener}；</li>
 *   <li>JUnit 4（{@code @RunWith(Cucumber.class)}）：SPI 不生效，必须
 *       {@code @CucumberOptions(plugin = {"…PwReportPlugin"})} 显式声明
 *       （本框架存量消费方即此路径）。</li>
 * </ul>
 *
 * <p><b>统一生命周期契约下的 BDD 薄适配器</b>：Cucumber 自带的 TestCaseStarted/Finished、Step
 * 结果与 Status 枚举，已天然覆盖 L2 定义的「开始 / 结束 / 失败 / 跳过」四类事件；重试由 Cucumber
 * rerun 机制以新的执行 ID 再走一遍完整生命周期表达，无需本插件计数。本插件在 TestCaseStarted
 * 直接调用 {@link com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher#begin}，
 * 让 caseId / logicalKey 一次绑定到上下文、报告和证据，业务仓不再需要任何场景钩子重复绑定。
 * kind/engine 在 {@code onRunStarted} 显式声明为 BDD/CUCUMBER，与 TDD 三引擎对拍同口径。</p>
 *
 * <p>事件处理规则（方案 v3 §4）：
 * <ul>
 *   <li>hook（{@link HookTestStep}）不入步骤树；{@code @Before} 失败 → 用例级根因，
 *       {@code @After}（含 step 级 hook）失败 → 用例级 warning 证据；</li>
 *   <li>Status 全枚举映射（{@link StatusMapper}），AMBIGUOUS → FAILURE + 步骤附注；</li>
 *   <li>outcomeId = {@code yyyyMMdd-HHmmss-<SHA-256 hex(case identity)>}；
 *       冲突后缀由总线负责；</li>
 *   <li>步骤句柄走线程本地栈——嵌套 @Step 在 glue 执行期间由 dispatcher 经总线
 *       CURRENT 管理，与本栈互不干扰（本栈只对 Cucumber 级步骤 push/pop）。</li>
 * </ul>
 */
public final class PwReportPlugin implements ConcurrentEventListener {

    private final ThreadLocal<CaseHandle> l2Handle = new ThreadLocal<>();
    private final ThreadLocal<StepHandle> caseHandle = new ThreadLocal<>();
    private final ThreadLocal<Deque<StepHandle>> stepStack = ThreadLocal.withInitial(ArrayDeque::new);
    /** Scenario Outline 行计数器（outlineKey → 已见行数），用于 exampleRowNumber（1 起）。 */
    private final java.util.Map<String, Integer> outlineRowCounter = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void setEventPublisher(EventPublisher publisher) {
        publisher.registerHandlerFor(TestRunStarted.class, this::onRunStarted);
        publisher.registerHandlerFor(TestCaseStarted.class, this::onCaseStarted);
        publisher.registerHandlerFor(TestStepStarted.class, this::onStepStarted);
        publisher.registerHandlerFor(TestStepFinished.class, this::onStepFinished);
        publisher.registerHandlerFor(TestCaseFinished.class, this::onCaseFinished);
        publisher.registerHandlerFor(TestRunFinished.class, this::onRunFinished);
    }

    // ---------------------------------------------------------------- handlers

    private void onRunStarted(TestRunStarted event) {
        // 同一 JVM 二次运行不得从上一轮 N+1 起算；稳定行号缺失时也要从 1 重新开始。
        outlineRowCounter.clear();
        bus().setSource(ReportBus.ReportSource.CUCUMBER); // 兼容旧读者
        // D6：互斥判定读 kind/engine，不再依赖 source；BDD 路在此显式声明身份。
        LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");
    }

    private void onCaseStarted(TestCaseStarted event) {
        TestCase tc = event.getTestCase();
        String uri = tc.getUri() == null ? "" : tc.getUri().toString();
        // BDD 插件是唯一身份源：TestCaseStarted 即经 L2 绑定 ScenarioContext、报告与证据，
        // 业务仓不需要任何 @Before/@After 钩子来重复绑定随机 Scenario.getId()。
        CaseIdentity identity = CaseIdentity.bdd(
                "CUCUMBER", uri, tc.getLine(), tc.getName(), null, safeTags(tc.getTags()));
        CaseHandle started = LifecycleDispatcher.begin(identity);
        l2Handle.set(started);
        StepHandle handle = bus().currentHandle();
        if (handle == null || handle.isNoop()) {
            handle = StepHandle.ofCase(identity.caseId());
        }
        caseHandle.set(handle);
        stepStack.get().clear();

        // 手工用例标记：标签含 @manual → 不执行、报告记录为手工（与 Serenity 语义对齐）。
        // 真正的"跳过执行"由测试侧 @Before 钩子（检测到该标签即 skip）配合完成。
        if (tc.getTags() != null && tc.getTags().stream()
                .anyMatch(t -> "@manual".equals(t) || "manual".equals(t))) {
            bus().markManual(handle);
        }

        // Scenario Outline 探测（Cucumber 7：keyword 含 "Outline"）→ 标注 outline，供 sink 端分组聚合
        if (tc.getKeyword() != null && tc.getKeyword().contains("Outline")) {
            String outlineKey = OutcomeIdFactory.featureBaseName(uri) + "/" + tc.getName();
            // Cucumber 的 TestCase.getLine() 是 example 行的稳定位置；并行执行时事件到达顺序
            // 不影响它。只有旧版本/合成事件拿不到行号时才退回计数器（RunStarted 已清零）。
            int rowNumber = tc.getLine() > 0
                    ? tc.getLine()
                    : outlineRowCounter.merge(outlineKey, 1, Integer::sum);
            bus().markOutline(handle, outlineKey, rowNumber);
        }
    }

    private void onStepStarted(TestStepStarted event) {
        TestStep step = event.getTestStep();
        if (!(step instanceof PickleStepTestStep pickle)) {
            return; // hook 不记入步骤树（§4.3）
        }
        Step gherkin = pickle.getStep();
        String description = describe(gherkin);
        // Gherkin 参数：DataTable / DocString（2026-10-18 新增；非此类步骤为 null）
        StepArgument argument = gherkin.getArgument();
        List<List<String>> dataTable = null;
        String docString = null;
        if (argument instanceof DataTableArgument table) {
            dataTable = table.cells();
        } else if (argument instanceof DocStringArgument doc) {
            docString = doc.getContent();
        }
        StepHandle handle = bus().stepStarted(description, gherkin.getLine(), dataTable, docString);
        stepStack.get().push(handle);
    }

    private void onStepFinished(TestStepFinished event) {
        TestStep step = event.getTestStep();
        Result result = event.getResult();
        if (step instanceof PickleStepTestStep) {
            StepHandle handle = stepStack.get().poll();
            if (handle == null || handle.isNoop()) {
                return; // 防御：start 丢失或总线未激活
            }
            TestResult mapped = StatusMapper.toTestResult(result.getStatus());
            if (mapped == null) {
                // UNUSED（步骤定义不存在）：不产生结果，但仍必须收尾句柄——
                // 否则该步骤永久留在树里且 result 为 null（渲染成 UNKNOWN 幽灵步），
                // 且 current 线程上下文不回落，嵌套子步骤会被挂到这个死步骤下。
                bus().stepFinished(handle, null, null);
                return;
            }
            bus().stepFinished(handle, mapped, result.getError());
            if (result.getStatus() == Status.AMBIGUOUS) {
                bus().attachEvidence(handle, StatusMapper.AMBIGUOUS_NOTE);
            }
            return;
        }
        if (step instanceof HookTestStep hook && result.getStatus() == Status.FAILED) {
            StepHandle currentCase = caseHandle.get();
            if (currentCase == null || currentCase.isNoop()) {
                return;
            }
            if (hook.getHookType() == HookType.BEFORE) {
                bus().recordBeforeHookFailure(currentCase, result.getError());
            } else {
                bus().recordAfterHookWarning(currentCase, result.getError());
            }
        }
    }

    private void onCaseFinished(TestCaseFinished event) {
        Result result = event.getResult();
        StepHandle handle = caseHandle.get();
        TestResult mapped = StatusMapper.toTestResult(result.getStatus());
        Throwable error = result.getError();
        //  Cucumber 按 PASSED 构造 Result 之后，框架才结算出的 MONITOR 断言失败：
        //  CucumberWithPw 会在 JUnit 层把该 case 判红，报告必须同步标红，
        //  否则又出现「IDEA / surefire 红、框架报告绿」的不一致。
        //  peek() 不消费——判决由 Runner 的 fireTestFinished 统一取走。
        //  登记发生在 FrameworkCucumberEventListener 的 TestCaseFinished 处理器内；
        //  CucumberWithPw.FRAMEWORK_PLUGINS 保证它先于本插件注册，故此处必能读到。
        AssertionError verdict = RouteAssertionVerdict.peek();
        if (verdict != null && mapped == TestResult.SUCCESS) {
            mapped = TestResult.FAILURE;
            error = verdict;
        }
        com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult coreResult =
                toCoreResult(mapped);
        try {
            CaseHandle caseL2Handle = l2Handle.get();
            if (coreResult == com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.FAILURE
                    || coreResult == com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.ERROR) {
                LifecycleDispatcher.failure(caseL2Handle, error);
            } else if (coreResult == com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.SKIPPED) {
                LifecycleDispatcher.skipped(caseL2Handle, error);
            }
            LifecycleDispatcher.finish(caseL2Handle, coreResult, error, result.getDuration().toMillis());
        } finally {
            l2Handle.remove();
            caseHandle.remove();
            stepStack.remove();
        }
    }

    private void onRunFinished(TestRunFinished event) {
        // 先抓住开跑时绑定的总线：finishRun 会清空绑定，之后再取 bus() 会落到默认总线，
        // 运行期替换默认总线时旧总线的 source 就永远留在 CUCUMBER。
        ReportBus startedBus = bus();
        LifecycleRunDispatcher.finishRun();
        startedBus.setSource(ReportBus.ReportSource.GENERIC); // 兼容旧读者
    }

    // ---------------------------------------------------------------- internals

    /** 报告语义结果 → L2 语义结果；引擎特有状态收敛到 UNKNOWN，避免框架核心被报告方言污染。 */
    private static com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult toCoreResult(
            TestResult result) {
        if (result == null) {
            return com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.UNKNOWN;
        }
        return switch (result) {
            case SUCCESS -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.SUCCESS;
            case FAILURE -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.FAILURE;
            case ERROR -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.ERROR;
            case PENDING -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.PENDING;
            case SKIPPED -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.SKIPPED;
            case UNDEFINED, IGNORED -> com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult.UNKNOWN;
        };
    }

    private ReportBus bus() {
        // 与 run 边界共用同一绑定总线；运行期替换默认总线不会让 case 写旧总线、run 写新总线。
        return ReportBusLifecycleRunSink.currentRunBus();
    }

    private static String describe(Step gherkin) {
        String keyword = gherkin.getKeyword();
        String text = gherkin.getText();
        StringBuilder sb = new StringBuilder();
        if (keyword != null && !keyword.isBlank()) {
            sb.append(keyword.trim()).append(' ');
        }
        sb.append(text == null ? "" : text);
        return sb.toString().trim();
    }

    private static List<String> safeTags(List<String> tags) {
        return tags == null ? List.of() : tags;
    }
}
