package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate.CleanStateRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L2 生命周期唯一入口：把用例身份一次绑定到上下文、报告和证据三处。
 *
 * <p>固定动作：{@link ScenarioContext#begin(String, String)} 先于事件端口调用，执行 ID 与稳定逻辑键
 * 一次绑定两处，因此 TDD 也一定有 {@code currentScenarioId()}，证据不再塌缩为 {@code "-"}。
 * 同一用例重复 begin 幂等；
 * 同一线程切换到另一个用例时先按未知结果收尾旧用例，避免上下文泄漏。</p>
 */
public final class LifecycleDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleDispatcher.class);
    private static final ThreadLocal<ActiveCase> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<CaseHandle> LAST_FINISHED = new ThreadLocal<>();
    /** 可观测的残留计数：WARN 模式下也能被诊断 / 门禁读取。 */
    private static final AtomicLong RESIDUE_EVENTS = new AtomicLong();

    private LifecycleDispatcher() {
    }

    /** 用例开始；返回句柄给调用方，结束时原样传回 {@link #finish}。 */
    public static CaseHandle begin(CaseIdentity identity) {
        Objects.requireNonNull(identity, "identity must not be null");
        ActiveCase active = ACTIVE.get();
        if (active != null && sameLogicalCase(active.identity(), identity)) {
            return active.handle();
        }
        if (active != null) {
            LOGGER.warn("L2 case replaced without finish: {} -> {}",
                    active.identity().caseId(), identity.caseId());
            finish(active.handle(), TestResult.UNKNOWN,
                    new IllegalStateException("case replaced before finish"), 0L);
        }

        // 与 BDD @Before 钩子同口径：先看见上一用例残留，再复位到基线。
        // 必须在绑定新 case 前做，否则残留会被误认为属于新用例。
        // begin 阶段不失败快：残留应归因到上一个用例的 finish。
        checkCleanState("before begin");
        resetCleanState();
        ScenarioContext.begin(identity.caseId(), identity.logicalKey());
        CaseHandle handle;
        try {
            handle = LifecycleEventSinkRegistry.get().caseStarted(identity);
            if (handle == null) {
                handle = CaseHandle.of(identity.caseId(), null);
            }
        } catch (Throwable t) {
            // 消费层故障不得改变被测用例：核心绑定已完成，继续返回可用句柄。
            LOGGER.warn("L2 caseStarted sink failed for {}: {}", identity.caseId(), t.toString());
            handle = CaseHandle.of(identity.caseId(), null);
        }
        ACTIVE.set(new ActiveCase(identity, handle, Thread.currentThread()));
        LAST_FINISHED.remove();
        return handle;
    }

    /** 用例结束；先通知消费层，再清理上下文，保证收尾期间的证据仍归属本用例。 */
    public static void finish(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
        if (handle == null || handle.equals(LAST_FINISHED.get())) {
            return;
        }
        ActiveCase active = ACTIVE.get();
        // 跨线程 / 无活跃用例时不得通知消费层，更不得清理别的线程绑定的上下文。
        if (active == null) {
            LOGGER.warn("L2 finish ignored: no active case on this thread for handle {}", handle.caseId());
            return;
        }
        if (active.owner() != Thread.currentThread()) {
            // 句柄可能被跨线程传走；只在该 case 的归属线程收尾，外部线程不得提前解绑。
            LOGGER.warn("L2 finish ignored: handle {} belongs to thread {}",
                    handle.caseId(), active.owner().getName());
            return;
        }
        // 句柄可能携带带后缀的 outcomeId（ReportBus 对同名用例加 -2/-3），
        // 因此按句柄对象判等；同时兼容仅携带基础 caseId 的合成句柄（装配/收尾兜底）。
        if (!active.handle().equals(handle) && !active.identity().caseId().equals(handle.caseId())) {
            LOGGER.warn("L2 finish ignored: handle {} does not match active case {}",
                    handle.caseId(), active.identity().caseId());
            return;
        }
        // 上下文以 begin 时绑定的身份 id 登记，收尾必须用同一 id，否则带后缀的 outcomeId 解不开绑定。
        String boundId = active.identity().caseId();
        List<String> residue = List.of();
        try {
            LifecycleEventSinkRegistry.get().caseFinished(
                    active.handle(), result == null ? TestResult.UNKNOWN : result,
                    error, Math.max(0L, durationMs));
        } catch (Throwable t) {
            LOGGER.warn("L2 caseFinished sink failed for {}: {}", boundId, t.toString());
        } finally {
            try {
                ScenarioContext.end(boundId);
            } catch (Throwable t) {
                LOGGER.warn("L2 context cleanup failed for {}: {}", boundId, t.toString());
            }
            // 与 BDD @After 钩子同口径：收尾后先观察残留，再无条件复位，供下一用例复用线程。
            residue = checkCleanState("after finish");
            resetCleanState();
            LAST_FINISHED.set(active.handle());
            // 消费层在 caseFinished 回调内仍可读 currentCaseId()/currentIdentity()；
            // 全部通知与上下文清理完成后才释放线程绑定。
            ACTIVE.remove();
        }
        // 严格模式在复位和解绑之后才抛，残留归因到刚结束的用例，且不阻断清理。
        if (!residue.isEmpty() && ConfigRegistry.CLEAN_STATE_STRICT.booleanValue()) {
            throw new IllegalStateException("L2 clean state residue after finish: " + residue);
        }
    }

    // ---------------------------------------------------------------- 进行中事件（failure / skip / retry）

    /**
     * 发出失败事件。引擎在捕获失败的当刻调用；不改变绑定，收尾仍由 {@link #finish} 完成。
     *
     * <p>与 {@link #finish} 共用同一组守卫（当前线程、活跃用例、句柄匹配），但刻意不检查也不写
     * {@code LAST_FINISHED}：失败信号发生在收尾之前；收尾之后的迟到信号因 {@code ACTIVE} 已清除而自动 no-op。</p>
     */
    public static void failure(CaseHandle handle, Throwable error) {
        emitSignal(handle, "failure", (sink, bound) -> sink.caseFailed(bound, error));
    }

    /** 发出跳过事件（如 JUnit {@code AssumptionViolatedException}、TestNG 跳过）。 */
    public static void skipped(CaseHandle handle, Throwable reason) {
        emitSignal(handle, "skipped", (sink, bound) -> sink.caseSkipped(bound, reason));
    }

    /** 发出重试事件：同一逻辑用例开启第 {@code attempt} 次尝试（从 2 起）。 */
    public static void retried(CaseHandle handle, int attempt, Throwable previousError) {
        emitSignal(handle, "retried", (sink, bound) -> sink.caseRetried(bound, attempt, previousError));
    }

    /**
     * 进行中事件的统一守卫：只有归属线程、句柄与活跃用例匹配的信号才送达消费层，且消费层异常被隔离。
     * 抽取为单一入口，failure / skipped / retried 三类事件共用同一套护栏，避免各写一份产生语义漂移。
     */
    private static void emitSignal(CaseHandle handle, String event,
                                   java.util.function.BiConsumer<LifecycleEventSink, CaseHandle> emitter) {
        if (handle == null) {
            return;
        }
        ActiveCase active = ACTIVE.get();
        if (active == null) {
            LOGGER.warn("L2 {} ignored: no active case on this thread for handle {}", event, handle.caseId());
            return;
        }
        if (active.owner() != Thread.currentThread()) {
            LOGGER.warn("L2 {} ignored: handle {} belongs to thread {}",
                    event, handle.caseId(), active.owner().getName());
            return;
        }
        if (!active.handle().equals(handle) && !active.identity().caseId().equals(handle.caseId())) {
            LOGGER.warn("L2 {} ignored: handle {} does not match active case {}",
                    event, handle.caseId(), active.identity().caseId());
            return;
        }
        try {
            // 送达绑定时的句柄（带 nativeHandle），与 finish 一致，消费层可据此关联 begin 的原生句柄。
            emitter.accept(LifecycleEventSinkRegistry.get(), active.handle());
        } catch (Throwable t) {
            LOGGER.warn("L2 {} sink failed for {}: {}", event, active.identity().caseId(), t.toString());
        }
    }

    /**
     * 检查用例边界上的可清理状态残留。SPI 故障只告警，绝不在此处抛错；
     * 严格模式的失败由 {@link #finish} 在复位完成后统一抛出。
     */
    private static List<String> checkCleanState(String phase) {
        List<String> dirty = List.of();
        try {
            dirty = CleanStateRegistry.dirtyNames();
            if (!dirty.isEmpty()) {
                RESIDUE_EVENTS.incrementAndGet();
                LOGGER.warn("L2 clean state dirty {}: {}", phase, dirty);
            }
        } catch (Throwable t) {
            LOGGER.debug("L2 clean state check failed ({}): {}", phase, t.toString());
        }
        return dirty;
    }

    /** 自启动以来观察到的用例边界残留次数（WARN 模式下同样可观测）。 */
    public static long cleanStateResidueCount() {
        return RESIDUE_EVENTS.get();
    }

    /** 仅供单测隔离：清零残留计数。 */
    static void resetResidueCountForTest() {
        RESIDUE_EVENTS.set(0L);
    }

    /** 复位全部注册状态；失败降级为日志，不改变测试行为。 */
    private static void resetCleanState() {
        try {
            CleanStateRegistry.resetAll();
        } catch (Throwable t) {
            LOGGER.warn("L2 clean state reset failed: {}", t.toString());
        }
    }

    /** 幂等键：caseId 相同但引擎/范式不同时视为不同用例，保证三引擎对拍各产出一份事件。 */
    private static boolean sameLogicalCase(CaseIdentity a, CaseIdentity b) {
        return a.caseId().equals(b.caseId()) && a.kind() == b.kind() && a.engine().equals(b.engine());
    }

    /** 当前线程是否仍有 L2 用例在飞行中（供适配器自检）。 */
    public static boolean isActive() {
        return ACTIVE.get() != null;
    }

    /** 当前线程的 L2 caseId（执行 ID）；无绑定返回 {@code null}。 */
    public static String currentCaseId() {
        ActiveCase active = ACTIVE.get();
        return active == null ? null : active.identity().caseId();
    }

    /** 当前线程的稳定逻辑键；无绑定返回 {@code null}。 */
    public static String currentLogicalCaseKey() {
        ActiveCase active = ACTIVE.get();
        return active == null ? null : active.identity().logicalKey();
    }

    /** 当前线程的完整身份；无绑定返回 {@code null}。 */
    public static CaseIdentity currentIdentity() {
        ActiveCase active = ACTIVE.get();
        return active == null ? null : active.identity();
    }

    private record ActiveCase(CaseIdentity identity, CaseHandle handle, Thread owner) {
    }
}
