package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.DownloadRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestAttachment;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationRunListener;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.HttpPushSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.LocalReportSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.LogSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.step.PwStepFactory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.console.ConsoleCapture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 报告总线——线程安全的录制中枢（方案 v3 §5，R1/R2/R3/R4）。
 *
 * <p>三条不变式：
 * <ol>
 *   <li><b>证据入 bus 必经 ScrubGate</b>（attachEvidence 内部执行，调用方无法绕过）；</li>
 *   <li><b>sink fan-out 逐个 try/catch</b>——一个 sink 死，不影响测试本身与其他 sink；</li>
 *   <li><b>finishRun 永不抛</b>——JSON 优先、HTML 降级、失败只记日志与 metrics。</li>
 * </ol>
 *
 * <p>并发模型：{@code ConcurrentHashMap<outcomeId, RecordingSession>} + 显式
 * {@link StepHandle}。零参便捷 API 仅限场景线程（ThreadLocal 解析）；跨线程必须
 * {@link #captureHandle()} 后显式传句柄。
 *
 * <p>kill-switch：{@code pw.report.enabled=false} → 所有 API 静默 no-op / 直通，
 * 测试行为与无本模块一致。
 */
public final class ReportBus {

    /**
     * 报告数据来源——用于防止 Cucumber 路（{@code PwReportPlugin}）与 FrameworkListener 桥接重复计数。
     */
    public enum ReportSource {
        /** Cucumber 事件源：PwReportPlugin 已产出 outcome，FrameworkListener 桥接退化为 no-op。 */
        CUCUMBER,
        /** 通用 / 非 Cucumber（Serenity-bus 驱动）：由 FrameworkListener 桥接产出 outcome。 */
        GENERIC
    }

    private static final Logger log = LoggerFactory.getLogger(ReportBus.class);

    /** 单一逻辑 run 的默认 scope；Failsafe 重跑由同一总线上的第二次 startRun 表达。 */
    public static final String DEFAULT_RUN_SCOPE = "default";

    private static volatile ReportBus defaultBus;

    private final PwReportsConfig config;
    private final ScrubGate scrub;
    private final ConcurrentHashMap<String, RecordingSession> sessions = new ConcurrentHashMap<>();
    /** rerun 轮次：identity（baseId 去掉时间戳后的 SHA 摘要）→ 首轮分配的 outcomeId。 */
    private final ConcurrentHashMap<String, String> sessionIdentities = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<ReportSink> sinks = new CopyOnWriteArrayList<>();
    private final ThreadLocal<StepHandle> current = new ThreadLocal<>();

    private final AtomicLong sinkErrors = new AtomicLong();
    private final AtomicLong unattributedArtifacts = new AtomicLong();
    private final AtomicBoolean runFinished = new AtomicBoolean(false);
    /** 已完成且可继承会话的 scope；只有同一 scope 再次 startRun 才按 rerun 处理。 */
    private final Set<String> finishedRunScopes = ConcurrentHashMap.newKeySet();
    private volatile String runScope = DEFAULT_RUN_SCOPE;
    /** 本轮是否为同一 scope 的重跑轮次（保留首轮会话）。 */
    private volatile boolean rerunRound;
    private volatile boolean enabled;

    /** 当前报告数据来源（运行级，兼容旧读者；新逻辑一律读 kind/engine）。 */
    private volatile ReportSource source = ReportSource.GENERIC;
    /** 本轮范式 / 引擎（D6）：与 ReportSource 解耦，供 FrameworkListener 桥接做互斥判定。 */
    private volatile CaseKind runKind = CaseKind.TDD;
    private volatile String runEngine = "";

    public ReportBus(PwReportsConfig config) {
        this.config = config;
        this.scrub = new ScrubGate(config.getExtraScrubPatterns(), 256);
        this.enabled = config.isEnabled();
        if (this.enabled) {
            ConsoleCapture.install();
            sinks.add(new LocalReportSink(config));
            sinks.add(new LogSink());
            if (config.isPushEnabled() && config.getPushUrl() != null && !config.getPushUrl().isBlank()) {
                sinks.add(new HttpPushSink(config));
            }
        }
        // 迁移监听器必须随总线装配且与迁移开关无关：开关可能在 run 开跑后才打开，
        // 等首条证据才装会永久错过 RunStarted 与首个 CaseStarted。
        MigrationRunListener.install(this);
    }

    // ---------------------------------------------------------------- singleton

    /** 进程级默认总线（Cucumber 插件 / @Step dispatcher / glue 共用）。 */
    public static ReportBus getDefault() {
        ReportBus b = defaultBus;
        if (b == null) {
            synchronized (ReportBus.class) {
                b = defaultBus;
                if (b == null) {
                    b = new ReportBus(PwReportsConfig.load());
                    defaultBus = b;
                }
            }
        }
        return b;
    }

    /** 框架/测试装配入口：替换默认总线；旧总线的推送线程在此关闭，避免泄漏。 */
    public static void installDefault(ReportBus bus) {
        synchronized (ReportBus.class) {
            if (defaultBus != null) {
                defaultBus.close();
            }
            defaultBus = bus;
        }
    }

    /** 已安装的默认总线；{@code null} 表示当前进程没有报告总线（如纯 API 编程式调用）。 */
    public static ReportBus installed() {
        return defaultBus;
    }

    /**
     * 追加一个 sink（事件监听）。用于运行期旁路消费 {@link ReportEvent} 的功能模块，
     * 与构造期内置的本地/日志/推送 sink 同一套隔离语义：抛异常只记 sink error，不影响测试。
     */
    public void registerSink(ReportSink sink) {
        if (sink != null) {
            sinks.add(sink);
        }
    }

    /** 关闭所有 sink（推送线程等）。幂等，可重复调用。 */
    public void close() {
        for (ReportSink sink : sinks) {
            try {
                sink.close();
            } catch (Throwable t) {
                log.warn("sink {} close failed", sink.name(), t);
            }
        }
    }

    // ---------------------------------------------------------------- run lifecycle

    /** 开跑（Cucumber TestRunStarted 触发）。幂等：重复调用只重置状态。 */
    public void startRun() {
        startRun(DEFAULT_RUN_SCOPE);
    }

    /**
     * 带 run scope 的开跑。scope 仅作内部/测试隔离，业务不配置；默认 scope 下同一总线
     * 第二次 startRun 即 Failsafe rerun。
     *
     * <p>部署约束：同 JVM 顺序执行多个独立 runner / suite 时，若复用同一条默认总线，
     * 后一个 runner 也会被当作 rerun 并合并首轮会话（不区分 Failsafe 重跑与新套件）。
     * 需要隔离时必须换 {@link ReportBus} 实例或由装配层提供显式边界；不得靠业务配置 run scope。
     */
    public void startRun(String scope) {
        if (!enabled) {
            return;
        }
        String effective = scope == null || scope.isBlank() ? DEFAULT_RUN_SCOPE : scope;
        // Failsafe rerunFailingTestsCount 会在同一 JVM 内分多轮重跑：同一 scope 已 finishRun 后
        // 再 startRun 才算 rerun，保留首轮会话，避免首轮通过但未参与重跑的用例被清掉。
        rerunRound = finishedRunScopes.contains(effective);
        if (!rerunRound) {
            sessions.clear();
            sessionIdentities.clear();
        }
        finishedRunScopes.remove(effective);
        runScope = effective;
        runFinished.set(false);
        current.remove(); // 防止本线程残留的用例级 ThreadLocal 句柄
        sinkErrors.set(0); // 让 getSinkErrorCount() 反映"本轮"而非跨轮累计值
        //  向各 sink 派发整场开始：清掉 sink 侧进程级残留（LocalReportSink 的 writtenIds/errors 等，P1-9）。
        for (ReportSink sink : sinks) {
            try {
                sink.onRunStarted(rerunRound);
            } catch (Throwable t) {
                log.warn("sink {} onRunStarted failed", sink.name(), t);
            }
        }
    }

    /**
     * 收尾。永不抛（R4）。
     *
     * <p>顺序：① 快照全部 session → ② fan-out RunFinished（LocalReportSink 在其中完成
     * sweep 补写 / HTML 渲染 / summary / index / assets，每项独立 try/catch）。
     * 二次调用静默返回（ObjectFactory.stop 与插件 TestRunFinished 双触发安全）。
     */
    public void finishRun() {
        if (!enabled) {
            return;
        }
        if (!runFinished.compareAndSet(false, true)) {
            return;
        }
        try {
            fanOut(new RunFinishedEvent(List.copyOf(orderForReport(collectOutcomes()))));
        } catch (Throwable t) {
            log.error("finishRun failed; JSON preserved where written", t);
        } finally {
            finishedRunScopes.add(runScope);
        }
    }

    /** 当前 run scope；测试与诊断可据此确认是否走了预期的 rerun 继承路径。 */
    public String currentRunScope() {
        return runScope;
    }

    /**
     * 报告顺序确定化——{@link #finishRun} 与 {@link #outcomeSnapshots} 共用。
     *
     * <p>{@code sessions} 是 {@link ConcurrentHashMap}，{@code new HashMap<>(sessions).values()} 迭代是
     * <b>hash 序</b>：非确定性、无业务含义、跨运行不稳定，令 index / feature 分组 / per-case 列表 /
     * CSV / JUnit-XML 的顺序不可预期。改为两级稳定排序：
     * <ol>
     *   <li><b>同 feature 聚合</b>：feature 之间按该 feature 首个场景的 {@code startTime} 排序
     *       （保持执行流，而非字母序——报告读者关心"先跑了什么"）；</li>
     *   <li><b>feature 内按 {@code startTime}</b>（{@code RecordingSession#toOutcome} 产出 ISO-8601 UTC，
     *       同一次运行格式一致，字典序=时间序）。</li>
     * </ol>
     * {@code startTime} 为 {@code null}（未记录开始时间的兜底路径）或 feature 名缺失（归一为 {@code ""}）
     * 的场景仍确定性地参与排序（前者沉底、后者相邻聚合），比较器保持全序、不抛——
     * 不影响 {@code finishRun} 永不抛的不变式。输入列表不被修改。
     */
    static List<TestOutcome> orderForReport(List<TestOutcome> outcomes) {
        List<TestOutcome> ordered = new ArrayList<>(outcomes);
        Map<String, String> featureFirstSeen = new HashMap<>();
        for (TestOutcome o : ordered) {
            String feature = featureKey(o);
            //  HashMap.merge 不接受 null 值（startTime 可能为 null）→ 显式 get/put 取更早者。
            //  用「首次开始时间」排序：rerun 轮把重跑用例的 startTime 覆盖成重跑时刻，
            //  若按 startTime 排，重跑的用例会被甩到列表末尾、顺序随重跑跳变（2026-11-11）。
            featureFirstSeen.put(feature, earlierStart(featureFirstSeen.get(feature), firstStartOf(o)));
        }
        ordered.sort(java.util.Comparator
                .comparing((TestOutcome o) -> featureFirstSeen.get(featureKey(o)),
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(ReportBus::firstStartOf,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        return ordered;
    }

    /** 收集全部 session 的 POJO 投影（hash 序；排序见 {@link #orderForReport}）。 */
    private List<TestOutcome> collectOutcomes() {
        List<TestOutcome> out = new ArrayList<>();
        for (RecordingSession s : new HashMap<>(sessions).values()) {
            out.add(s.toOutcome(scrub));
        }
        return out;
    }

    /** feature 分组键：{@code userStory.storyName}；缺失归一为 {@code ""}（相邻聚合，按首场景时间参与排序）。 */
    private static String featureKey(TestOutcome o) {
        UserStory story = o.getUserStory();
        String name = story == null ? null : story.getStoryName();
        return name == null ? "" : name;
    }

    /** 用例首次开始时间（rerun 后仍指向首轮）；旧数据缺失时回退 {@code startTime}。 */
    private static String firstStartOf(TestOutcome o) {
        String first = o.getFirstStartTime();
        return first == null || first.isBlank() ? o.getStartTime() : first;
    }

    /** 取更早的 ISO-8601 时间串（同运行格式一致，字典序=时间序）；任一为 {@code null} 取另一个。 */
    private static String earlierStart(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    // ---------------------------------------------------------------- case lifecycle

    /**
     * 用例开始。冲突 id（outline 同名 / 重试插件重发）自动加 {@code -2/-3} 后缀（R7）。
     *
     * @param baseId    用例基础 ID（由 {@code OutcomeIdFactory} 按时间戳和 SHA-256 摘要生成）
     * @param feature   feature 名
     * @param scenario  场景名
     * @param tags      标签（不含 @）
     */
    public StepHandle startCase(String baseId, String feature, String scenario, List<String> tags) {
        return startCase(baseId, feature, scenario, tags, null);
    }

    public StepHandle startCase(String baseId, String feature, String scenario, List<String> tags, String featurePath) {
        return startCase(baseId, feature, scenario, tags, featurePath, null, null);
    }

    /**
     * L2 入口：除报告身份外，同时携带 {@code kind}/{@code engine}，避免范式与引擎混在一个 source 字段里。
     */
    public StepHandle startCase(String baseId, String feature, String scenario, List<String> tags,
                                String featurePath, CaseKind kind, String engine) {
        return startCase(baseId, feature, scenario, tags, featurePath, kind, engine, baseId);
    }

    /**
     * 完整 L2 入口：{@code canonicalCaseId} 是证据侧执行 ID，{@code outcomeId} 由
     * {@link #placeSession} 分配（同名冲突带 -2/-3）。两者都进 CaseStartedEvent，
     * 迁移报告按 canonical 关联证据、按 outcomeId 定位产物。
     */
    public StepHandle startCase(String baseId, String feature, String scenario, List<String> tags,
                                String featurePath, CaseKind kind, String engine, String canonicalCaseId) {
        return startCase(baseId, feature, scenario, tags, featurePath, kind, engine, canonicalCaseId, "");
    }

    /**
     * 完整 L2 入口：在 canonical 执行 ID 之外再携带跨轮稳定的 {@code logicalCaseKey}。
     * 无 API 证据的 case 依赖它进入报告后仍能与证据侧 case 同口径配对。
     */
    public StepHandle startCase(String baseId, String feature, String scenario, List<String> tags,
                                String featurePath, CaseKind kind, String engine, String canonicalCaseId,
                                String logicalCaseKey) {
        if (!enabled) {
            return StepHandle.NOOP;
        }
        String safeBase = (baseId == null || baseId.isBlank()) ? "scenario" : baseId;
        String canonical = canonicalCaseId == null || canonicalCaseId.isBlank() ? safeBase : canonicalCaseId;
        RecordingSession session = placeSession(safeBase, feature, scenario, tags, featurePath);
        StepHandle handle = StepHandle.ofCase(session.outcomeId());
        current.set(handle);
        // 用例级控制台捕获（钩子输出等）：压栈，步骤开始时再压步骤 sink 盖在上层
        ConsoleCapture.clear();
        ConsoleCapture.push((isError, line) -> session.appendConsole(isError, scrub.scrubLine(line)));
        fanOut(new CaseStartedEvent(session.outcomeId(), feature, scenario, kind, engine,
                canonical, logicalCaseKey));
        return handle;
    }

    /**
     * 标注某个 case 为 Scenario Outline 行（供 sink 端 {@code OutlineAggregator} 分组聚合）。
     * 幂等覆盖；总线未激活或 session 缺失时 no-op。表头 / 本行值暂不采集（缺省 null）。
     */
    public void markOutline(StepHandle handle, String outlineKey, int exampleRowNumber) {
        if (handle == null) {
            return;
        }
        RecordingSession s = sessions.get(handle.outcomeId());
        if (s != null) {
            s.markOutline(outlineKey, null, null, exampleRowNumber);
        }
    }

    /** 标注某 case 为手工用例（标签 @manual）：不执行、报告记录为手工。 */
    public void markManual(StepHandle handle) {
        if (handle == null) {
            return;
        }
        RecordingSession s = sessions.get(handle.outcomeId());
        if (s != null) {
            s.markManual();
        }
    }

    /** 浏览器日志写入指定 case（page console / page-error）；跨线程事件经 pw-web-ui 收尾 flush。 */
    public void appendBrowserConsole(StepHandle handle, boolean isError, String line) {
        if (handle == null || line == null) {
            return;
        }
        RecordingSession s = sessions.get(handle.outcomeId());
        if (s != null) {
            s.appendBrowserConsole(isError, line);
        }
    }

    /** 当前场景线程的用例句柄（lifecycle 收尾 flush 浏览器日志用）。 */
    public StepHandle currentHandle() {
        return current.get();
    }

    /**
     * 当前场景线程正在执行的用例 attempt（1 = 首轮，rerun 覆盖时递增）。
     * 无当前用例或尚未进入 session 时返回 1，采集侧按首轮兜底。
     */
    public int currentCaseAttempt() {
        StepHandle handle = current.get();
        if (handle == null || handle.outcomeId() == null) {
            return 1;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        return session == null ? 1 : session.attemptCount();
    }

    /** putIfAbsent 循环占位：并行 startCase 同 baseId 也保证 id 唯一。 */
    private RecordingSession placeSession(String baseId, String feature, String scenario,
                                          List<String> tags, String featurePath) {
        String identity = identityOf(baseId);
        if (rerunRound) {
            String previousId = sessionIdentities.get(identity);
            if (previousId != null) {
                //  重跑同一用例：沿用首轮 outcomeId（产物文件名稳定），整体覆盖为最新一轮结果。
                //  时间线元数据例外——继承首轮「首次开始时刻」并 attempt+1，否则整个运行的
                //  Started 会退化成最后一轮的重跑时刻（2026-11-11 用户反馈 index start 不对）。
                RecordingSession fresh = new RecordingSession(previousId, feature, scenario, tags,
                        featurePath, scrub, config.getOutputDir());
                fresh.inheritRunHistory(sessions.get(previousId));
                sessions.put(previousId, fresh);
                return fresh;
            }
        }
        String id = baseId;
        int suffix = 1;
        while (true) {
            RecordingSession candidate = new RecordingSession(id, feature, scenario, tags,
                    featurePath, scrub, config.getOutputDir());
            RecordingSession prev = sessions.putIfAbsent(id, candidate);
            if (prev == null) {
                sessionIdentities.put(identity, id);
                return candidate;
            }
            id = baseId + "-" + (++suffix);
            if (suffix > 999) {
                id = baseId + "-" + FrameworkClock.nanoTime(); // 理论兜底，不进正常路径
            }
        }
    }

    /**
     * baseId 的稳定身份：{@code yyyyMMdd-HHmmss-<SHA-256>} 去掉时间戳前缀后的摘要。
     * 用于 rerun 轮次定位同一用例的既有会话；非时间戳格式（测试 / 外部直接传入）原样返回。
     */
    private static String identityOf(String baseId) {
        int idx = baseId.lastIndexOf('-');
        if (idx > 0 && idx < baseId.length() - 1) {
            String tail = baseId.substring(idx + 1);
            if (tail.length() == 64) {
                boolean hex = true;
                for (int i = 0; i < tail.length(); i++) {
                    if (Character.digit(tail.charAt(i), 16) < 0) {
                        hex = false;
                        break;
                    }
                }
                if (hex) {
                    return tail;
                }
            }
        }
        return baseId;
    }

    /**
     * 用例结束。
     *
     * @param durationMs Cucumber 侧权威耗时；{@code <= 0} 时回退本地计时
     */
    public void finishCase(StepHandle handle, TestResult result, Throwable error, long durationMs) {
        // 场景级回收：per-thread 共享步骤库实例随场景结束释放（线程池复用时下一场景拿全新实例，
        // 对齐 Serenity per-Scenario StepFactory；与总线 enabled / 句柄是否 NOOP 无关，必清）。
        PwStepFactory.clearSharedCacheForThread();
        if (!enabled || handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        StepHandle cur = current.get();
        if (cur != null && cur.outcomeId().equals(handle.outcomeId())) {
            current.remove();
        }
        ConsoleCapture.clear();
        // 与 mountArtifact 共用 session 锁：finish 快照与 CaseFinished 事件必须和晚到产物更新原子有序。
        synchronized (session) {
            session.finish(result, error, durationMs);
            fanOut(new CaseFinishedEvent(session.toOutcome(scrub)));
        }
    }

    /** @Before hook 失败：记录用例级根因（首个优先），最终 result 由 Cucumber 落 FAILED。 */
    public void recordBeforeHookFailure(StepHandle caseHandle, Throwable error) {
        if (!enabled || caseHandle == null || caseHandle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(caseHandle.outcomeId());
        if (session != null) {
            session.recordRootFailure(error);
        }
    }

    /** @After hook 失败：用例级 warning 证据（不影响 result）。 */
    public void recordAfterHookWarning(StepHandle caseHandle, Throwable error) {
        if (!enabled || caseHandle == null || caseHandle.isNoop()) {
            return;
        }
        FailureLine line = describeThrowable(error);
        attachEvidence(caseHandle, "WARNING: hook failed: " + line);
    }

    /** L2 进行中失败信号：记录到用例证据并广播，收尾结果仍由 finishCase 决定。 */
    public void recordCaseFailure(StepHandle caseHandle, Throwable error) {
        recordCaseSignal(caseHandle, CaseSignalEvent.Signal.FAILED, 0, error);
    }

    /** L2 跳过信号：记录到用例证据并广播，最终 result 由适配器 finish 时给出。 */
    public void recordCaseSkipped(StepHandle caseHandle, Throwable reason) {
        recordCaseSignal(caseHandle, CaseSignalEvent.Signal.SKIPPED, 0, reason);
    }

    /** L2 重试信号：attempt 从 2 起，previousError 可为 null。 */
    public void recordCaseRetried(StepHandle caseHandle, int attempt, Throwable previousError) {
        recordCaseSignal(caseHandle, CaseSignalEvent.Signal.RETRIED, Math.max(2, attempt), previousError);
    }

    private void recordCaseSignal(StepHandle caseHandle, CaseSignalEvent.Signal signal,
                                  int attempt, Throwable cause) {
        if (!enabled || caseHandle == null || caseHandle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(caseHandle.outcomeId());
        if (session == null) {
            return;
        }
        String reason = cause == null ? "" : scrub.scrubLine(describeThrowable(cause).toString());
        session.recordLifecycleSignal(signal, attempt, reason);
        fanOut(new CaseSignalEvent(caseHandle.outcomeId(), signal, attempt, reason));
    }

    /**
     * API 监控失败条目（跨线程安全：显式句柄版）——独立于 {@link #recordApiOperation}
     * 的失败通道，只收失败；进 per-case JSON 的 {@code apiMonitorFailures} 与
     * {@code monitor-failures.html}。用例级（不挂步骤树），≤200 条，入 bus 必经 ScrubGate。
     */
    public void recordApiMonitorFailure(StepHandle handle, String raw) {
        if (!enabled || handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            session.appendApiMonitorFailure(scrub.scrubLine(raw));
        }
    }

    /** 场景线程内零参版：取当前句柄记录监控失败（异步线程禁止——会解析错场景）。 */
    public void recordApiMonitorFailure(String raw) {
        recordApiMonitorFailure(captureHandle(), raw);
    }

    // ---------------------------------------------------------------- steps

    /**
     * 业务步骤开始（@Step dispatcher 入口）。场景线程内隐式嵌套到当前句柄之下。
     *
     * @return 步骤句柄；总线未激活/不在用例内 → {@link StepHandle#NOOP}
     */
    public StepHandle stepStarted(String description) {
        return stepStarted(description, null);
    }

    public StepHandle stepStarted(String description, Integer lineNumber) {
        return stepStarted(description, lineNumber, null, null);
    }

    /**
     * 步骤开始（带 Gherkin 参数）。
     *
     * @param dataTable DataTable（行×列，含表头）；无则 null
     * @param docString DocString 内容；无则 null
     */
    public StepHandle stepStarted(String description, Integer lineNumber,
                                  List<List<String>> dataTable, String docString) {
        if (!enabled) {
            return StepHandle.NOOP;
        }
        StepHandle cur = current.get();
        if (cur == null || cur.isNoop()) {
            return StepHandle.NOOP;
        }
        RecordingSession session = sessions.get(cur.outcomeId());
        if (session == null) {
            return StepHandle.NOOP;
        }
        TestStep step = session.newStep(scrub.scrubLine(description), lineNumber, cur);
        step.setDataTable(dataTable);
        step.setDocString(docString);
        StepHandle handle = StepHandle.ofStep(cur.outcomeId(), step.getStepId(), cur);
        current.set(handle);
        // 步骤级控制台捕获：盖在用例级 sink 之上，本步骤内输出归本步骤
        ConsoleCapture.push((isError, line) -> session.appendStepConsole(step.getStepId(), isError, scrub.scrubLine(line)));
        return handle;
    }

    /**
     * 业务步骤结束。异常由 dispatcher 原样 rethrow（报告永不吞业务异常），此处仅记录。
     */
    public void stepFinished(StepHandle handle, TestResult result, Throwable error) {
        if (!enabled || handle == null || handle.isNoop() || handle.isCaseLevel()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        session.finishStep(handle.stepId(), result, error);
        if (handle.equals(current.get())) {
            StepHandle parent = handle.parent();
            current.set(parent == null ? StepHandle.ofCase(handle.outcomeId()) : parent);
        }
        ConsoleCapture.pop();
    }

    // ---------------------------------------------------------------- evidence

    /** 场景线程内零参版：挂到当前步骤（无当前步骤 → 用例级）。 */
    public void attachEvidence(String raw) {
        attachEvidence(captureHandle(), raw);
    }

    /** 显式句柄版：异步安全（R2）。进异步前 captureHandle，回调内传回来。 */
    public void attachEvidence(StepHandle handle, String raw) {
        if (!enabled || handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        String line = scrub.scrubLine(raw);
        if (handle.isCaseLevel()) {
            session.appendEvidence(line);
        } else {
            session.appendStepEvidence(handle.stepId(), line);
        }
    }

    /** 按显式用例 id 挂载用例级证据；与当前线程上下文无关（异步收尾用）。 */
    public void attachEvidenceToOutcome(String outcomeId, String raw) {
        if (outcomeId == null || outcomeId.isBlank()) {
            return;
        }
        attachEvidence(StepHandle.ofCase(outcomeId), raw);
    }

    /** API 操作记录（承接 SerenityReporter.recordApiOperation；≤500 条，脱敏同规则）。 */
    public void recordApiOperation(String raw) {
        recordApiOperation(captureHandle(), raw);
    }

    public void recordApiOperation(StepHandle handle, String raw) {
        if (!enabled || handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            session.appendApiOperation(handle.stepId(), scrub.scrubLine(raw));
        }
    }

    /** 结构化 REST 请求（{@code apiRequests}）：与 String 版同归属语义，但经 {@link ScrubGate#scrub} 全字段脱敏。 */
    public void recordApiOperation(ApiOperationRecord record) {
        recordApiOperation(captureHandle(), record);
    }

    /** 显式句柄版结构化 REST 请求：跨线程须先 {@link #captureHandle()}，再在回调内传回。 */
    public void recordApiOperation(StepHandle handle, ApiOperationRecord record) {
        if (!enabled || handle == null || handle.isNoop() || record == null) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            session.appendApiOperation(handle.stepId(), scrub.scrub(record));
        }
    }

    /** RouteDsl 路由注册记录（承接框架 {@code ReportingBridge.recordRouteRegistration}；用例级，always-rendered）。 */
    public void recordRouteRegistration(String raw) {
        recordRouteRegistration(captureHandle(), raw);
    }

    public void recordRouteRegistration(StepHandle handle, String raw) {
        if (!enabled || handle == null || handle.isNoop() || raw == null || raw.isEmpty()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            //  注册发生在哪个步骤就归到哪个步骤（RouteDsl 在步骤内调用 → handle 为 step 级）；
            //  步骤上下文外（@Before 钩子等）stepId 为 null → 回落用例级列表。
            session.appendRouteRegistration(handle.stepId(), scrub.scrubLine(raw));
        }
    }

    /** 进异步前调用：拿当前句柄（不在用例内 → NOOP）。 */
    public StepHandle captureHandle() {
        StepHandle h = current.get();
        return h == null ? StepHandle.NOOP : h;
    }

    /** 当前线程绑定的用例 id；异步收尾应使用 context 显式绑定的 outcome id。 */
    public String activeOutcomeId() {
        StepHandle local = current.get();
        return local == null || local.isNoop() ? null : local.outcomeId();
    }

    /** 当前线程的步骤 id；无本地步骤上下文时返回 null，不推测并行用例归属。 */
    public String activeStepId() {
        StepHandle local = current.get();
        if (local != null && !local.isNoop() && !local.isCaseLevel()) {
            return local.stepId();
        }
        return null;
    }

    /** 产物缺少明确用例上下文的次数；用于监控收尾/调用方漏传 outcome id。 */
    public long unattributedArtifactCount() {
        return unattributedArtifacts.get();
    }

    private void noteUnattributedArtifact(String kind) {
        long count = unattributedArtifacts.incrementAndGet();
        log.warn("Skipping {} artifact without an explicit outcome context (unattributed count={})", kind, count);
    }

    /**
     * 按<b>指定的 stepId</b> 记录一条 API 操作（供跨线程证据在入队时已抓取归属的场景使用）。
     *
     * <p>与 {@link #recordApiOperation(StepHandle, String)} 的差别：句柄由调用方在证据产生时捕获，
     * 而非在 flush 时解析——否则场景收尾时 {@code current} 已回落到用例级，所有证据都会被算作
     * 「用例级兜底」，per-case 页的步骤下就永远看不到 Route Captured。</p>
     *
     * <p>stepId 为空 / 该步骤已不在索引中时，自动回落用例级（与 {@code appendApiOperation} 语义一致）。</p>
     */
    public void recordApiOperationByStep(String stepId, String raw) {
        if (!enabled) {
            return;
        }
        if (stepId == null || stepId.isBlank()) {
            recordApiOperation(captureHandle(), raw);
            return;
        }
        StepHandle handle = captureHandle();
        if (handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            session.appendApiOperation(stepId, scrub.scrubLine(raw));
        }
    }

    /** 按显式 stepId 上报结构化 REST 请求；stepId 为空 / 步骤不存在时回落用例级，语义同 String 版。 */
    public void recordApiOperationByStep(String stepId, ApiOperationRecord record) {
        if (!enabled || record == null) {
            return;
        }
        if (stepId == null || stepId.isBlank()) {
            recordApiOperation(captureHandle(), record);
            return;
        }
        StepHandle handle = captureHandle();
        if (handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session != null) {
            session.appendApiOperation(stepId, scrub.scrub(record));
        }
    }

    // ---------------------------------------------------------------- screenshots

    /** 当前截图模式下，给定步骤结果是否应当采集（框架侧 FailureScreenshotHandler 用）。 */
    public boolean screenshotWanted(TestResult result) {
        if (!enabled) {
            return false;
        }
        return switch (config.getScreenshotMode()) {
            case FOR_FAILURES -> result != null && result.isFailure();
            case AFTER_EACH_STEP, BEFORE_AND_AFTER_EACH_STEP -> true;
            case DISABLED -> false;
        };
    }

    /**
     * 落一张截图（调用方已通过 {@link #screenshotWanted} 或显式采集决策）。
     * 写 {@code <output>/<outcomeId>/screenshots/step-NNN[-<slug>].png}，step 记录相对文件名。
     * 任何 IO 失败只记日志——截图缺失不拖累用例。
     */
    public void attachScreenshot(StepHandle handle, byte[] png) {
        if (!enabled || handle == null || handle.isNoop() || png == null || png.length == 0) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        // 先解析步骤（取描述用于可读截图名）；解析失败不影响截图落盘
        TestStep step = null;
        if (!handle.isCaseLevel()) {
            try {
                step = session.stepForWrite(handle.stepId());
            } catch (Throwable ignore) {
                step = null;
            }
        }
        String name = session.nextScreenshotName(step == null ? null : step.getDescription());
        Path target = config.getOutputDir().resolve(session.outcomeId()).resolve("screenshots").resolve(name);
        try {
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.write(target, png);
            if (step != null) {
                step.setScreenshot(name);
            }
        } catch (Throwable t) {
            log.warn("attachScreenshot failed for {} ({} bytes): {}", session.outcomeId(), png.length, t.toString());
        }
    }

    // ---------------------------------------------------------------- attachments

    /**
     * 业务层塞 HTML 附件到当前步骤（如业务汇总表、DOM dump、自定义卡片）。
     * 内容过 ScrubGate，但标签不过滤（自己人看自己的产物）。
     */
    public void attachHtml(String name, String htmlContent) {
        attachHtml(captureHandle(), name, htmlContent);
    }

    public void attachHtml(StepHandle handle, String name, String htmlContent) {
        attachAttachment(handle, new TestAttachment(name, "text/html", scrub.scrubLine(htmlContent)));
    }

    /** 业务层塞纯文本附件（如 console log、业务 JSON dump）。 */
    public void attachText(String name, String textContent) {
        attachText(captureHandle(), name, textContent);
    }

    public void attachText(StepHandle handle, String name, String textContent) {
        attachAttachment(handle, new TestAttachment(name, "text/plain", scrub.scrubLine(textContent)));
    }

    private void attachAttachment(StepHandle handle, TestAttachment attachment) {
        if (!enabled || handle == null || handle.isNoop()) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        if (handle.isCaseLevel()) {
            session.appendAttachment(attachment);
        } else {
            session.appendStepAttachment(handle.stepId(), attachment);
        }
    }

    /**
     * 当前用例的 trace 落点（{@code <outputDir>/<outcomeId>/trace.zip}）——经 {@code ReportingBridge#traceTarget()}
     * 指导框架<b>直接导出到此</b>，从源头避免"框架 traces/ + per-case"两份（也无须事后移动）。无活动句柄 /
     * 会话不存在时返回 {@code null}（框架落其固定 {@code traces/} 目录作证据兜底，非配置项）。
     */
    public Path traceTarget(StepHandle handle) {
        if (!enabled || handle == null || handle.isNoop()) {
            return null;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return null;
        }
        return config.getOutputDir().resolve(session.outcomeId()).resolve("trace.zip");
    }

    /**
     * 当前用例的截图落盘<b>目录</b>（{@code <outputDir>/<outcomeId>/screenshots}）——经
     * {@code ReportingBridge#screenshotTarget()} 指导框架把截图直接写到这里，
     * 不再散落在 {@code target/reports} 根目录（2026-10-20 用户反馈）。
     *
     * <p>与 {@link #traceTarget} 一致的无活动句柄语义：返回 {@code null} 时框架自选位置兜底。
     * 目录<b>不</b>在此处创建（框架侧负责创建），仅返回目标路径。
     */
    public Path screenshotTarget(StepHandle handle) {
        if (!enabled || handle == null || handle.isNoop()) {
            return null;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return null;
        }
        return config.getOutputDir().resolve(session.outcomeId()).resolve("screenshots");
    }

    /**
     * 当前用例的录屏落点（{@code <outputDir>/<outcomeId>/records}）——经 {@code ReportingBridge#videoTarget()}
     * 指导框架<b>直接录到 per-case 目录</b>，从源头避免「配置的全局 videoDir 先落一份、再搬进
     * per-case」的两份与中途失败。无活动句柄 / 会话不存在时返回 {@code null}
     * （框架回落其配置的录屏目录，由 {@link #attachVideo} 事后搬入）。
     */
    public Path videoTarget(StepHandle handle) {
        if (!enabled || handle == null || handle.isNoop()) {
            return null;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return null;
        }
        Path dir = config.getOutputDir().resolve(session.outcomeId()).resolve("records");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            log.debug("videoTarget dir creation failed for {}: {}", dir, e.toString());
        }
        return dir;
    }

    /**
     * 当前用例的失败页源码落点（{@code <outputDir>/<outcomeId>/page-source.html}）——经
     * {@code ReportingBridge#pageSourceTarget()} 指导框架直接把 {@code page.content()} 写到此处，
     * 与 trace/video 同源避免两份。无活动句柄 / 会话不存在时返回 {@code null}（框架跳过采集）。
     */
    public Path pageSourceTarget(StepHandle handle) {
        if (!enabled || handle == null || handle.isNoop()) {
            return null;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return null;
        }
        return config.getOutputDir().resolve(session.outcomeId()).resolve("page-source.html");
    }

    /**
     * 登记失败页源码：文件已由框架按 {@link #pageSourceTarget} 直接写到 per-case 目录，
     * 这里只设 {@code pageSourcePath}（文件就位，不拷贝）。兜底：文件在别处则搬入 per-case。
     */
    public void attachPageSource(StepHandle handle, java.nio.file.Path html) {
        if (!enabled || handle == null || handle.isNoop() || html == null) {
            return;
        }
        mountArtifact(handle.outcomeId(), html, "page-source.html", false,
                session -> session.setPageSourcePath(session.outcomeId() + "/page-source.html"));
    }

    /**
     * 按显式用例 id 解析 trace 落点（{@code <outputDir>/<outcomeId>/trace.zip}），供持有 context 绑定
     * outcome ID 的异步收尾线程使用。无对应会话时返回 {@code null}。
     */
    public Path traceTargetByOutcomeId(String outcomeId) {
        if (!enabled || outcomeId == null || outcomeId.isBlank()) {
            return null;
        }
        RecordingSession session = sessions.get(outcomeId);
        if (session == null) {
            return null;
        }
        return config.getOutputDir().resolve(session.outcomeId()).resolve("trace.zip");
    }

    /**
     * HAR 原始文件暂存落点（{@code <outputDir>/<outcomeId>/har.raw.har}）。
     *
     * <p>只是 Playwright 的写入目标；框架在 context.close() 后读回、脱敏并经
     * {@link #attachHarToOutcome} 挂到 {@code har.har}，原始暂存文件随之删除。
     * 无活动句柄 / 会话不存在时返回 {@code null}（框架回落配置目录）。</p>
     */
    public Path harTarget(StepHandle handle) {
        if (!enabled || handle == null || handle.isNoop()) {
            return null;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return null;
        }
        Path target = config.getOutputDir().resolve(session.outcomeId()).resolve("har.raw.har");
        try {
            java.nio.file.Files.createDirectories(target.getParent());
        } catch (java.io.IOException e) {
            log.debug("harTarget dir creation failed for {}: {}", target, e.toString());
        }
        return target;
    }

    /** 按显式用例 id 解析 HAR 原始文件暂存落点（语义同 {@link #harTarget}），供 context 绑定的异步收尾使用。 */
    public Path harTargetByOutcomeId(String outcomeId) {
        if (!enabled || outcomeId == null || outcomeId.isBlank()) {
            return null;
        }
        RecordingSession session = sessions.get(outcomeId);
        if (session == null) {
            return null;
        }
        Path target = config.getOutputDir().resolve(session.outcomeId()).resolve("har.raw.har");
        try {
            java.nio.file.Files.createDirectories(target.getParent());
        } catch (java.io.IOException e) {
            log.debug("harTargetByOutcomeId dir creation failed for {}: {}", target, e.toString());
        }
        return target;
    }

    /** 登记<b>已脱敏</b>的 HAR（当前线程句柄版）；返回是否真实挂载成功。原始 HAR 不得调用本方法。 */
    public boolean attachHar(StepHandle handle, java.nio.file.Path har) {
        if (!enabled || handle == null || har == null) {
            return false;
        }
        if (handle.isNoop()) {
            noteUnattributedArtifact("har");
            return false;
        }
        return attachHarToOutcome(handle.outcomeId(), har);
    }

    /**
     * 按<b>用例 id</b>挂载已脱敏 HAR：{@code mountArtifact(..., move=true)} 把脱敏文件移入
     * {@code <outcomeId>/har.har} 并设 {@code harPath}，不留下第二份；会话不存在时安全 no-op。
     * 返回 {@code true} 仅当文件真实落盘、字段已设置且已发出更新事件。
     */
    public boolean attachHarToOutcome(String outcomeId, java.nio.file.Path har) {
        return mountArtifact(outcomeId, har, "har.har", true, "har", session ->
                session.setHarPath(session.outcomeId() + "/har.har"));
    }

    /**
     * 按显式用例 id 解析录屏落点（{@code <outputDir>/<outcomeId>/records}），供持有 context 绑定
     * outcome ID 的异步收尾线程使用。无对应会话时返回 {@code null}。
     */
    public Path videoTargetByOutcomeId(String outcomeId) {
        if (!enabled || outcomeId == null || outcomeId.isBlank()) {
            return null;
        }
        RecordingSession session = sessions.get(outcomeId);
        if (session == null) {
            return null;
        }
        Path dir = config.getOutputDir().resolve(session.outcomeId()).resolve("records");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            log.debug("videoTargetByOutcomeId dir creation failed for {}: {}", dir, e.toString());
        }
        return dir;
    }

    /**
     * 登记场景录屏：把 webm 落入 {@code <outputDir>/<outcomeId>/records/} 并设
     * {@code videoPath}（报告页 “Playwright records” Tab 据此渲染播放器）。
     *
     * <p>与 {@link #attachTrace} 同策略：优先移动（消副本，录屏只有一份），失败则拷贝，
     * 绝不丢录像。任何 IO 失败只记日志。
     */
    public void attachVideo(StepHandle handle, java.nio.file.Path video) {
        if (!enabled || handle == null || video == null) {
            return;
        }
        if (handle.isNoop()) {
            noteUnattributedArtifact("video");
            return;
        }
        attachVideoToOutcome(handle.outcomeId(), video);
    }

    /**
     * 按<b>用例 id</b> 直接登记录屏 —— 不依赖线程上下文。
     *
     * <p>存在理由：context 关闭跑在 CloseGuard 的有界 worker 线程上（{@code close-bounded-*}），
     * 那个线程没有 {@code ThreadLocal} 用例上下文，只能靠用例 id 定位归属。
     * 会话不存在（已 finishCase）时安全 no-op——录像本身已落盘，只是不进报告。</p>
     */
    /**
     * 把产物（录像 / trace）安全落入 per-case 目录，绝不丢产物；源文件不存在时跳过。
     * 落盘策略：{@code moveWhenOutsideReport=true}（录像）恒 move（顺带清理 Playwright 临时文件）、
     * 失败 copy 兜底；{@code false}（trace）仅当源落在报告目录<b>内</b>才 move（消副本），
     * 目录外则 copy（保留框架侧原件，见 {@code ReportBusTraceTargetTest}）。
     *
     * <p>{@code onMounted} 在落盘成功后回调，由调用方设置对应 path / meta 字段。统一此前
     * attachVideo / attachTrace 两套近乎一致的"建目录 + move/copy + 设字段"逻辑，消除职责重复（#2）。</p>
     */
    private void mountArtifact(String outcomeId, java.nio.file.Path source, String relativeTarget,
                              boolean moveWhenOutsideReport,
                              java.util.function.Consumer<RecordingSession> onMounted) {
        mountArtifact(outcomeId, source, relativeTarget, moveWhenOutsideReport, null, onMounted);
    }

    private boolean mountArtifact(String outcomeId, java.nio.file.Path source, String relativeTarget,
                                  boolean moveWhenOutsideReport, String artifactKind,
                                  java.util.function.Consumer<RecordingSession> onMounted) {
        if (!enabled || outcomeId == null || outcomeId.isBlank() || source == null) {
            return false;
        }
        RecordingSession session = sessions.get(outcomeId);
        if (session == null) {
            return false;
        }
        try {
            if (!java.nio.file.Files.exists(source)) {
                log.debug("mountArtifact skipped (file absent): {}", source);
                return false;
            }
            java.nio.file.Path target = config.getOutputDir().resolve(session.outcomeId()).resolve(relativeTarget);
            java.nio.file.Files.createDirectories(target.getParent());
            //  必须按绝对路径比较：report 输出目录常为相对路径，而 Playwright 产物为绝对路径；
            //  此前用 Path.equals 比较相对 vs 绝对永远不等 → 对自身执行 move → 失败被吞（2026-10-21 反馈）。
            if (!source.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
                boolean insideReport = source.toAbsolutePath().normalize()
                        .startsWith(config.getOutputDir().toAbsolutePath().normalize());
                boolean move = moveWhenOutsideReport || insideReport;
                if (move) {
                    try {
                        java.nio.file.Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.io.IOException moveFailed) {
                        //  移动失败（文件被占用 / 跨卷）→ 拷贝兜底，绝不丢产物
                        java.nio.file.Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } else {
                    java.nio.file.Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            // 与 finishCase 共用 session 锁：产物字段设置、快照与更新事件发出必须原子有序，
            // 否则 CaseFinished 的旧快照可能在更新事件之后落盘，覆盖晚到产物字段。
            synchronized (session) {
                onMounted.accept(session);
                // close 后才落盘的产物晚于 CaseFinishedEvent：必须回写 JSON 真相源。
                if (artifactKind != null && !artifactKind.isBlank()) {
                    fanOut(new CaseOutcomeUpdatedEvent(session.toOutcome(scrub), artifactKind));
                }
            }
            return true;
        } catch (Throwable t) {
            log.warn("mountArtifact failed for {} ({}): {}", session.outcomeId(), source, t.toString());
            return false;
        }
    }

    public void attachVideoToOutcome(String outcomeId, java.nio.file.Path video) {
        mountArtifact(outcomeId, video, "records/" + video.getFileName().toString(), true, "video",
                session -> session.setVideoPath(
                        session.outcomeId() + "/records/" + video.getFileName().toString()));
    }

    /**
     * 挂载 Playwright trace.zip 并设 {@code tracePath}（报告页 "Play trace" 按钮据此深链 Trace Viewer）。
     * <p>正常路径：框架已按 {@link #traceTarget} 把 trace 直接写到 {@code <outcomeId>/trace.zip}，
     * 本方法仅登记 {@code tracePath}（文件就位，不拷贝不移动——trace 全程只有一份）。
     * <p>兜底路径：调用方传来的是<b>其它位置</b>的文件（如外部直接调 API、或框架未指导落点而落到
     * 固定 {@code traces/} 后被消费）→ 落入 per-case：源在报告目录内则移动（消副本），目录外/移动失败则拷贝，
     * 绝不丢 trace。
     */
    public void attachTrace(StepHandle handle, java.nio.file.Path traceZip) {
        attachTrace(handle, traceZip, null, null, 0L);
    }

    /**
     * 挂载 trace 并附带录制窗口（起止时刻 + 时长）——报告页 Trace 卡片据此展示
     * 「录制窗口 / 时长」。任一时点为 {@code null} 时省略对应行，不影响 path / 播放按钮。
     */
    public void attachTrace(StepHandle handle, java.nio.file.Path traceZip,
                            String traceStartTime, String traceEndTime, long traceDurationMs) {
        if (!enabled || handle == null || traceZip == null) {
            return;
        }
        if (handle.isNoop()) {
            noteUnattributedArtifact("trace");
            return;
        }
        attachTraceToOutcome(handle.outcomeId(), traceZip, traceStartTime, traceEndTime, traceDurationMs);
    }

    /**
     * 按<b>用例 id</b> 直接挂载 trace —— 不依赖线程上下文。
     *
     * <p>存在理由与 {@link #attachVideoToOutcome} 同：context 关闭跑在 CloseGuard 的有界 worker
     * 线程上（{@code close-bounded-*}），那个线程没有 {@code ThreadLocal} 用例上下文，只能靠用例 id
     * 定位归属。会话不存在（已 finishCase）时安全 no-op——trace 本身已落盘，只是不进报告。</p>
     */
    public void attachTraceToOutcome(String outcomeId, java.nio.file.Path traceZip,
                                     String traceStartTime, String traceEndTime, long traceDurationMs) {
        mountArtifact(outcomeId, traceZip, "trace.zip", false, "trace",
                session -> {
                    session.setTracePath(session.outcomeId() + "/trace.zip");
                    session.setTraceMeta(traceStartTime, traceEndTime, traceDurationMs);
                });
    }

    /**
     * 挂载一个可下载文件附件（如下载的文件）。文件会被拷到
     * {@code <outputDir>/<outcomeId>/<filename>}，并附一条指向它的文本证据。
     */
    public void attachDownloadableFile(StepHandle handle, Path file) {
        if (!enabled || handle == null || handle.isNoop() || file == null) {
            return;
        }
        RecordingSession session = sessions.get(handle.outcomeId());
        if (session == null) {
            return;
        }
        try {
            Path target = config.getOutputDir()
                    .resolve(session.outcomeId())
                    .resolve(file.getFileName().toString());
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            attachText(handle, "DOWNLOAD: " + file.getFileName(),
                    "Downloadable file archived at " + session.outcomeId() + "/" + file.getFileName());
            //  结构化登记：供 per-case 报告「Downloads」Tab 罗列/链接下载文件（additive-only）。
            session.appendDownload(new DownloadRecord(
                    "DOWNLOAD: " + file.getFileName(),
                    file.getFileName().toString(),
                    session.outcomeId() + "/" + file.getFileName(),
                    FrameworkClock.instant().toString()));
        } catch (Throwable t) {
            log.warn("attachDownloadableFile failed for {}: {}", session.outcomeId(), t.toString());
        }
    }

    /** 便捷版：场景线程内解析当前步骤句柄。 */
    public void attachDownloadableFile(Path file) {
        attachDownloadableFile(captureHandle(), file);
    }

    // ---------------------------------------------------------------- state

    /** session 内部快照（同包测试用；渲染走事件）。 */
    Map<String, RecordingSession> sessionsSnapshot() {
        return new HashMap<>(sessions);
    }

    /**
     * 全部用例的 POJO 投影（只读断言 API：测试门禁 / 框架接缝如
     * {@code AutoBrowserProcessor.readScenarioTags} 换靶后读取场景状态）。
     */
    public List<TestOutcome> outcomeSnapshots() {
        return List.copyOf(orderForReport(collectOutcomes()));
    }

    /** 已录用例数。 */
    public int sessionCount() {
        return sessions.size();
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 运行时标记报告数据来源（Cucumber 路由 {@code PwReportPlugin} 设置；默认 {@link ReportSource#GENERIC}）。 */
    public void setSource(ReportSource source) {
        this.source = source == null ? ReportSource.GENERIC : source;
    }

    /** 当前报告数据来源（兼容旧读者；互斥请读 {@link #runKind()}）。 */
    public ReportSource getSource() {
        return source;
    }

    /** 标注本轮范式/引擎：BDD 由 {@code PwReportPlugin} 在 run started 时声明。 */
    public void markRunIdentity(CaseKind kind, String engine) {
        this.runKind = kind == null ? CaseKind.TDD : kind;
        this.runEngine = engine == null ? "" : engine;
    }

    /** 本轮范式；默认 TDD（通用 FrameworkListener 桥接路）。 */
    public CaseKind runKind() {
        return runKind;
    }

    /** 本轮引擎；默认空串。 */
    public String runEngine() {
        return runEngine;
    }

    /** 运行时 kill-switch（测试用；生产走 pw.report.enabled 启动属性）。 */
    public void setEnabled(boolean value) {
        this.enabled = value;
    }

    public PwReportsConfig config() {
        return config;
    }

    public long sinkErrorCount() {
        return sinkErrors.get();
    }

    // ---------------------------------------------------------------- internals

    private record FailureLine(String type, String message) {
    }

    private static FailureLine describeThrowable(Throwable t) {
        if (t == null) {
            return new FailureLine("unknown", "");
        }
        String message = t.getMessage();
        if (message == null || message.isEmpty()) {
            message = t.getClass().getName();
        }
        return new FailureLine(t.getClass().getSimpleName(), message);
    }

    private void fanOut(ReportEvent event) {
        for (ReportSink sink : sinks) {
            try {
                sink.accept(event);
            } catch (Throwable t) {
                sinkErrors.incrementAndGet();
                log.warn("sink {} failed on {} (total sink errors: {})",
                        sink.name(), event.type(), sinkErrors.get(), t);
            }
        }
    }
}
