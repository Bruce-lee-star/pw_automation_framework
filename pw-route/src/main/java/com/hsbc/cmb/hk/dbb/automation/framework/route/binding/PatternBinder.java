package com.hsbc.cmb.hk.dbb.automation.framework.route.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.route.RouteRuntime;
import com.hsbc.cmb.hk.dbb.automation.framework.route.diag.CoverageScope;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.ApiSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteCapability;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Pattern 绑定 —— 每个 pattern 对应一个 Playwright 原生 {@code context.route()} 注册。
 *
 * <p>职责：
 * <ul>
 *   <li>把规则注册到驱动（对应 Playwright 客户端 {@code Router.RouteInfo}，即"驱动层 1 个 handler"）；</li>
 *   <li>事件到达时仅转发给 {@code RouteDispatcher}（裁决在事件线程外分层进行，本类不做任何阻塞操作）；</li>
 *   <li>持有原生 {@code AutoCloseable} 句柄，{@link #close()} 精确注销，幂等且线程安全。</li>
 * </ul>
 *
 * <p>并发安全：{@code closed} 原子标志保证注销恰好执行一次；句柄在构造期写入（final），读取无需额外同步。
 *
 * <p><b>协议调用有界等待（2026-09-28 收口，2026-09-29 探针复核）</b>：{@code context.route()} /
 * {@code nativeHandle.close()}（= {@code context.unroute}）最终都是 Playwright 客户端的
 * {@code sendMessage("setNetworkInterceptionPatterns", …, NO_TIMEOUT)}（{@code BrowserContextImpl:745-747}，
 * <b>客户端自身不设超时</b>，且由调用线程自己泵消息），驱动不响应时会无限阻塞调用线程。
 * 故 bind/unroute 统一收口到 {@link GuardedDriverCall} 原语（daemon 线程 + 有界等待，固定 30s/10s）。</p>
 *
 * <p><b>2026-09-29 探针结论（更正旧表述）</b>：该调用<b>并非</b>长时间挂起 —— 界值之后约 3~5 秒即结束，
 * 以 {@code Object doesn't exist: worker@/frame@}（或看门狗中断产物 {@code Failed to read message}）抛错。
 * 根因是客户端 {@code Connection.dispatch} 未按消息隔离异常：一条"引用已释放对象"的事件会把当时正在
 * 等待回执的调用一起带崩。<b>2026-09-30 起</b>框架不再使用自建补丁客户端，直接依赖上游官方 stock
 * {@code playwright-java}（版本见根 pom {@code <playwright.version>}）—— 该客户端缺陷<b>不再由本仓库修补</b>；
 * 本层的有界等待 + 超时处置是唯一兜底。故仍<b>不做</b>瞬时错误重试或异常嗅探；看门狗保留为"驱动真卡死"的兜底。</p>
 *
 * <p><b>注册失败处理（2026-09-29 修订：按规则能力决定，行为类 fail-closed）</b>：
 * <ol>
 *   <li><b>行为类能力</b>（{@code MOCK} / {@code MODIFY_REQUEST} / {@code DELAY}）→ {@code FAIL_FAST}：
 *       注册失败即<b>响亮失败</b>。规则没生效却继续跑，断言口径会被静默改变，不可接受；</li>
 *   <li><b>观测类能力</b>（{@code MONITOR}）→ {@code WARN_AND_ABANDON}：允许降级
 *       （返回 {@link #isDegraded()} 的惰性绑定 + ERROR 告警），因其失败不影响用例正确性。</li>
 * </ol>
 * 降级绑定持有 {@link #NOOP_HANDLE 空句柄}，故 {@link #close()} 行为与正常路径一致（仍走 SPI 与幂等注销）。
 * 残留驱动层 handler 会随 context 关闭被 Playwright 自动释放，绝不阻塞调用线程或清理主链。</p>
 */

public final class PatternBinder implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(PatternBinder.class);

    /** 降级绑定的空句柄：保证 {@link #close()} 与正常路径同构（仍经 SPI、幂等、无副作用）。 */
    private static final AutoCloseable NOOP_HANDLE = () -> { };

    private final BrowserContext context;
    private final String pattern;
    private final RouteRuntime runtime;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 守护重绑（unroute + route）与注销，避免同 pattern 并发注册交错驱动调用。 */
    private final Object rebindLock = new Object();
    private volatile boolean degraded;
    private volatile AutoCloseable nativeHandle;
    /** 当前原生路由的 times（null=不限次数）；规则变更时据此判断是否需要重绑。 */
    private volatile Integer nativeTimes;
    /**
     * 有限次数的剩余可调用次数（null=不限）。Playwright 在次数用尽后会把原生 handler 自行摘除，
     * 客户端收不到通知；本计数用于识别"驱动绑定已耗尽"，避免同 pattern 重新注册时因 times 相同
     * 误判无需重绑而永久失去拦截。
     */
    private volatile AtomicInteger remainingInvocations;

    private PatternBinder(BrowserContext context, String pattern, RouteRuntime runtime,
                          AutoCloseable nativeHandle, boolean degraded, Integer nativeTimes,
                          AtomicInteger remainingInvocations) {
        this.context = context;
        this.pattern = pattern;
        this.runtime = runtime;
        this.nativeHandle = nativeHandle;
        this.degraded = degraded;
        this.nativeTimes = nativeTimes;
        this.remainingInvocations = remainingInvocations;
    }

    /**
     * 创建并注册绑定。
     *
     * @param context 目标 BrowserContext
     * @param spec    规则（pattern 取自 spec）
     * @param runtime 所属运行时（事件转发目标）
     */
    public static PatternBinder bind(BrowserContext context, ApiSpec spec, RouteRuntime runtime) {
        Integer times = spec.nativeTimes();
        AtomicInteger remaining = times == null ? null : new AtomicInteger(times);
        AutoCloseable handle = doBind(context, spec, runtime, times, remaining);
        if (handle != null) {
            // 首次成功注册即宣告覆盖范围：此刻"HTTP 缓存被绕开"才成立，且揭示 SW / 下载 /
            // 重定向 / 导航代次四条观测边界（一次性，JVM 内只告警一次，不影响任何行为）。
            CoverageScope.announceOnce();
            return new PatternBinder(context, spec.pattern(), runtime, handle, false, times, remaining);
        }
        if (isFailClosed(spec)) {
            // A conforming FAIL_FAST guard throws instead of returning null; never degrade silently here.
            throw new IllegalStateException("[Route] route registration failed for pattern="
                    + spec.pattern() + " capability=" + spec.capability());
        }
        reportDegradedRegistration(spec, GuardedDriverCall.bindBoundMs());
        return new PatternBinder(context, spec.pattern(), runtime, NOOP_HANDLE, true, times, remaining);
    }

    /**
     * 执行一次驱动注册（{@code context.route}），次数取 {@code times}（null=不限）。
     * 行为类能力失败即抛（fail-closed），观测类能力降级返回 null。
     */
    private static AutoCloseable doBind(BrowserContext context, ApiSpec spec, RouteRuntime runtime,
                                        Integer times, AtomicInteger remaining) {
        // Wildcard normalisation of the pattern; spec.pattern() keeps the business-level endpoint
        // (response pairing matches on ApiSpec, not on the URL).
        String glob = RoutePatterns.normalize(spec.pattern());
        long bindBoundMs = GuardedDriverCall.bindBoundMs();
        // Behaviour-affecting rules (MOCK / MODIFY_REQUEST / DELAY) are FAIL-CLOSED: registering them is
        // meaningless unless it really took effect, and running the case without them would silently change
        // its assertion baseline. MONITOR only observes, so it may degrade.
        // NOTE (2026-09-29): the previous "record the action error to tell a genuine failure apart from a
        // timeout" trick is gone -- it could not be made reliable (the guard interrupts the abandoned call,
        // whose interrupt fallout then looked like a genuine error) and it re-introduced exception sniffing.
        return GuardedDriverCallRegistry.channelFor(context).guarded(
                "bind:" + spec.pattern(), bindBoundMs,
                isFailClosed(spec) ? GuardedDriverCall.OnTimeout.FAIL_FAST
                        : GuardedDriverCall.OnTimeout.WARN_AND_ABANDON,
                () -> {
                    Consumer<Route> handler = route -> {
                        if (remaining != null) {
                            remaining.decrementAndGet();
                        }
                        onRoute(route, runtime, spec.pattern());
                    };
                    return context.route(glob, handler,
                            times == null ? null
                                    : new BrowserContext.RouteOptions().setTimes(times));
                });
    }

    private static boolean isFailClosed(ApiSpec spec) {
        return spec.capability() != RouteCapability.MONITOR;
    }

    /** 注册超时降级告警：行为影响面 + 恢复严格语义的方法，缺一不可（避免"静默失效"）。 */
    private static void reportDegradedRegistration(ApiSpec spec, long bindBoundMs) {
        LOGGER.error("[Route] route registration DEGRADED for pattern='{}' capability={} - no reply within {}ms; "
                        + "this rule is INERT for this case (its mock/monitor will NOT apply).",
                spec.pattern(), spec.capability(), bindBoundMs);
        if (spec.capability() != RouteCapability.MONITOR) {
            LOGGER.warn("[Route] DEGRADED rule '{}' is BEHAVIOUR-AFFECTING (capability={}) - the case will run "
                            + "WITHOUT this mock/modify/delay, so its behaviour may differ from the intended scenario.",
                    spec.pattern(), spec.capability());
        }
    }

    private static void onRoute(Route route, RouteRuntime runtime, String pattern) {
        // 事件线程入口：全程无阻塞（终结命令走 sendMessageAsync；fetch 在本线程就地执行）
        runtime.dispatch(route, pattern);
    }

    public String pattern() {
        return pattern;
    }

    /** 是否因注册超时被降级：驱动层未生效（规则仍在内存中发布，但不参与任何 mock/monitor 行为）。 */
    public boolean isDegraded() {
        return degraded;
    }

    /** 当前原生路由的 times（null=不限次数）供运行时判断是否需要重绑。 */
    public Integer nativeTimes() {
        return nativeTimes;
    }

    /**
     * 同 pattern 规则变更时同步次数限制（评审 #90）。
     *
     * <p>Playwright 原生路由不支持原地改 times，须先 unroute 旧句柄、再以新 times 重新 route。
     * 次数无变化时不触碰驱动（同 pattern 覆盖但仍保持原次数的常见路径零额外协议调用）。
     * 次数作用于整个 pattern 的原生路由，会同时影响挂在该 pattern 上的 monitor / mock 等能力位。
     *
     * @param spec         触发本次变更的规则（决定 pattern / 能力 / fail-closed 策略）
     * @param effectiveTimes 合并视图的次数（null=不限；由调用方按整条 pattern 的所有能力位算出）
     * @return {@code true}=已生效（含次数未变）；{@code false}=已关闭或撤销未确证
     */
    public boolean updateTimes(ApiSpec spec, Integer effectiveTimes) {
        Integer desired = effectiveTimes;
        synchronized (rebindLock) {
            if (closed.get()) {
                return false;
            }
            AtomicInteger currentRemaining = remainingInvocations;
            boolean exhausted = currentRemaining != null && currentRemaining.get() <= 0;
            if (java.util.Objects.equals(nativeTimes, desired) && !exhausted) {
                return true;
            }
            // 撤销旧绑定：与 close 同口径 WARN_AND_ABANDON；界内无回包仍继续重绑，
            // 未确证状态由调用方（RouteRuntimeImpl）标记 runtime degraded 兜底。
            // 次数已耗尽时 Playwright 已自行摘除原生 handler，无需再 unroute。
            Object ack = Boolean.TRUE;
            if (!exhausted) {
                ack = GuardedDriverCallRegistry.channelFor(context).guarded("unroute:" + pattern,
                        GuardedDriverCall.unrouteBoundMs(), GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
                            nativeHandle.close();
                            return Boolean.TRUE;
                        });
            }
            AtomicInteger nextRemaining = desired == null ? null : new AtomicInteger(desired);
            AutoCloseable handle;
            try {
                handle = doBind(context, spec, runtime, desired, nextRemaining);
            } catch (RuntimeException e) {
                // 旧句柄已注销、新绑定失败：必须清状态，避免后续注册误判"次数未变"而不再重试
                nativeHandle = NOOP_HANDLE;
                nativeTimes = null;
                remainingInvocations = null;
                degraded = true;
                throw e;
            }
            if (handle == null) {
                // MONITOR 降级：保留空句柄 + degraded 标记，清理链与首次绑定同构
                nativeHandle = NOOP_HANDLE;
                degraded = true;
                reportDegradedRegistration(spec, GuardedDriverCall.bindBoundMs());
            } else {
                nativeHandle = handle;
                degraded = false;
                CoverageScope.announceOnce();
            }
            nativeTimes = desired;
            remainingInvocations = nextRemaining;
            return Boolean.TRUE.equals(ack);
        }
    }

    /**
     * 注销绑定（不关心结论）。幂等、线程安全；语义与 {@link #closeConfirmed()} 完全一致，
     * 仅丢弃确证结论。降级绑定持有空句柄，故本方法与正常路径同构。
     */
    @Override
    public void close() {
        closeConfirmed();
    }

    /**
     * 注销绑定并返回<b>是否确证</b>（2026-09-28，T2+：撤销必须可判定）。
     *
     * <p><b>为什么必须回传结论</b>：{@code unroute} 与 {@code route} 同为客户端的
     * {@code setNetworkInterceptionPatterns}（{@code NO_TIMEOUT} + 调用线程自己泵消息，
     * 见 {@code BrowserContextImpl:715-722} / {@code ChannelOwner.runUntil}）。现状用
     * {@link GuardedDriverCall.OnTimeout#WARN_AND_ABANDON} 只 WARN、不置位 ⇒
     * 「用例收尾是否真的恢复如初」从未被判定。本方法把结论显式化：收到 ack ⇒ 客户端与驱动一致
     * （下发是全量快照、单连接 FIFO 有序）；界内无回包/异常 ⇒ <b>状态不可确证</b>，
     * 调用方须按不变式 I-9 丢弃 Context 重建。</p>
     *
     * <p><b>幂等</b>：重复调用返回 {@code true}（已撤销过）。注意<b>不重试</b>：一旦某次撤销未确证，
     * 本实例不再尝试（{@code closed} 已置位），未确证状态由调用方（{@code RouteRuntimeImpl}）记录并
     * 升级为 degraded，交由"丢弃重建"兜底。</p>
     *
     * @return {@code true}=已确证撤销（含幂等重复调用与降级空句柄）；{@code false}=界内无回包，不可确证
     */
    public boolean closeConfirmed() {
        if (!closed.compareAndSet(false, true)) {
            return true;
        }
        synchronized (rebindLock) {
            Object ack = GuardedDriverCallRegistry.channelFor(context).guarded("unroute:" + pattern,
                    GuardedDriverCall.unrouteBoundMs(), GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
                        nativeHandle.close();
                        return Boolean.TRUE;
                    });
            return Boolean.TRUE.equals(ack);
        }
    }

    @Override
    public String toString() {
        return "PatternBinder{pattern='" + pattern + "', closed=" + closed.get()
                + ", degraded=" + degraded + '}';
    }
}
