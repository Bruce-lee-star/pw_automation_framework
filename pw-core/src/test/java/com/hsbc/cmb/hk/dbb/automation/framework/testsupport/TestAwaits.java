package com.hsbc.cmb.hk.dbb.automation.framework.testsupport;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 时序敏感用例的<b>统一等待/场景判定原语</b>（墙钟抖动治理，2026-11-29）。
 *
 * <p><b>它治理的是哪一类问题</b>：框架把"非阻塞"动作交给模块自有的 daemon helper 线程
 * （{@code route-delay} / {@code route-driver} / {@code async-pool}），
 * 而用例常用"睡 N 毫秒 + 单次检查"或"很小的时间窗"来断言这些线程已经做完事。宿主机/VM 只要
 * 把 helper 线程的唤醒拖后（实测常态 100ms 量级，极端数秒；`LockSupport.parkNanos` 与
 * `ScheduledThreadPoolExecutor` 的 `awaitNanos` 都会超时迟到），用例就会把
 * <b>"helper 线程醒得慢"误判成"被测语义回归"</b>，且失败信息里没有任何现场。
 *
 * <p><b>注意</b>：{@code NORM_PRIORITY-1} 这一诱因已在框架侧收口（{@code FrameworkThreads}
 * 角色化：承载截止时间的线程恒为 normal 优先级，见 {@code ThreadPriorityPolicyTest}）。
 * 但等待原语仍然必需 —— 唤醒延迟剩下的来源（GC、宿主机调度、容器配额）框架层消除不掉。
 *
 * <p><b>因此这里固化三条规则</b>（新增时序敏感用例必须走本类，不要再写固定 sleep + 单次断言）：
 * <ol>
 *   <li><b>等事件，不等时间</b>：{@link #event(String)} 等的是条件成立这一<b>事件</b>；
 *       {@link #FAILURE_DETECTOR_MS} 只是"判定失败"的上限，不是被测时延；</li>
 *   <li><b>失败必须自带现场</b>：超时抛出的 {@link AssertionError} 附带已等时长、轮次、
 *       {@code System.nanoTime()} 是否倒退、以及调用方提供的诊断（计数/队列/线程栈），
 *       从而能区分"任务没跑（调度慢）"与"任务被丢弃/语义错"；</li>
 *   <li><b>场景是否成立要被判定</b>：若某个契约要求"动作在被测截止时刻前已经跑起来"
 *       （如超时取消、超时丢弃），helper 线程醒得慢会让场景根本没成立。此时用
 *       {@link #retryScenario} 声明"本次未覆盖 ⇒ 限度内重试"，而不是把未覆盖当成回归失败，
 *       也不是无声跳过。</li>
 * </ol>
 *
 * <p><b>@apiNote framework-internal（仅测试使用；经 test-jar 供各模块测试复用）</b>。</p>
 */
public final class TestAwaits {

    /**
     * 统一的「失败判定上限」（毫秒）：helper 线程唤醒延迟<b>不得</b>被判成语义回归。
     *
     * <p>默认 30s，可用 {@code -Dtest.wait.timeoutMs=...} 覆盖（CI 可收紧/放宽而不改用例源码）。
     * 约束：用例里不要再出现"5s 窗口""2s 上限"这类一次性字面量——它们就是抖动的来源。</p>
     */
    public static final long FAILURE_DETECTOR_MS = Long.getLong("test.wait.timeoutMs", 30_000L);

    /** 场景覆盖度：决定 {@link #retryScenario} 是重试还是通过。 */
    public enum Coverage {
        /** 场景已成立（被测契约真正被覆盖），无需重试。 */
        COVERED,
        /** 环境没让场景成立（helper 线程没在截止时刻前跑起来）——限度内重试。 */
        NOT_COVERED
    }

    /** 一次时序敏感场景的尝试；真实回归应直接抛断言异常，不要返回 {@link Coverage#NOT_COVERED}。 */
    @FunctionalInterface
    public interface Scenario {
        Coverage run(int attempt) throws Exception;
    }

    private TestAwaits() {
    }

    /**
     * 声明一个"等待事件"的等待器。
     *
     * @param description 事件的可读描述（出现在超时信息里）
     */
    public static Event event(String description) {
        return new Event(description);
    }

    /**
     * 执行时序敏感场景：{@link Coverage#NOT_COVERED} 时限度内重试，全部未覆盖则以带现场的断言失败。
     *
     * <p>语义边界：<b>只有"环境没让场景成立"才允许返回 {@code NOT_COVERED}</b>；任何被测语义不达标
     * 必须直接抛断言异常（立即失败，不重试）——否则重试会掩盖真实回归。</p>
     *
     * @param name        场景描述（失败信息用）
     * @param attempts    最大尝试次数
     * @param diagnostics 现场提供者（失败信息用；可为 null）
     * @param scenario    单次尝试
     */
    public static void retryScenario(String name, int attempts, Supplier<String> diagnostics,
                                     Scenario scenario) throws Exception {
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (scenario.run(attempt) == Coverage.COVERED) {
                return;
            }
        }
        throw new AssertionError("连续 " + attempts + " 次都未能让场景成立（helper 线程未在截止时刻前跑起来）："
                + name + " | " + render(diagnostics));
    }

    /** 指定前缀的线程名与当前栈（失败现场用，区分"队列没被消费"与"已被取走但未进入任务体"）。 */
    public static String threadStacks(String... namePrefixes) {
        StringBuilder sb = new StringBuilder("[");
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        for (Map.Entry<Thread, StackTraceElement[]> entry : all.entrySet()) {
            String name = entry.getKey().getName();
            if (!matches(namePrefixes, name)) {
                continue;
            }
            sb.append(name).append('/').append(entry.getKey().getState()).append('@');
            StackTraceElement[] stack = entry.getValue();
            int frames = Math.min(6, stack.length);
            for (int i = 0; i < frames; i++) {
                sb.append(stack[i]).append(i + 1 < frames ? " | " : "");
            }
            sb.append("; ");
        }
        return sb.append(']').toString();
    }

    private static boolean matches(String[] prefixes, String name) {
        for (String prefix : prefixes) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String render(Supplier<String> diagnostics) {
        if (diagnostics == null) {
            return "<no diagnostics>";
        }
        try {
            String detail = diagnostics.get();
            return detail == null || detail.isEmpty() ? "<no diagnostics>" : detail;
        } catch (RuntimeException e) {
            return "<diagnostics unavailable: " + e + ">";
        }
    }

    /**
     * 事件等待器：每轮先执行 {@link #pump}（例如 main 线程 drain），再检查条件；条件成立即返回已等毫秒数。
     *
     * <p>条件不成立且到达上限时 {@link #until} 抛出带现场的 {@link AssertionError}；
     * {@link #tryUntil} 返回 {@code false} 交由调用方决策（用于"场景是否成立"的判定）。</p>
     */
    public static final class Event {

        private final String description;
        private long budgetMs = FAILURE_DETECTOR_MS;
        private long pollMs = 20L;
        private Runnable pump = () -> { };
        private Supplier<String> diagnostics;

        private Event(String description) {
            this.description = description;
        }

        /** 每轮轮询前执行的副作用（如 {@code drainMainThreadActions}）；默认无。 */
        public Event pump(Runnable roundAction) {
            if (roundAction != null) {
                this.pump = roundAction;
            }
            return this;
        }

        /** 覆盖失败判定上限（毫秒）；不调用则用 {@link #FAILURE_DETECTOR_MS}。 */
        public Event atMost(long millis) {
            this.budgetMs = Math.max(1L, millis);
            return this;
        }

        /** 轮询间隔（毫秒，默认 20）；仅用于控制唤醒频率，不影响判定语义。 */
        public Event pollEvery(long millis) {
            this.pollMs = Math.max(1L, millis);
            return this;
        }

        /** 失败现场提供者：计数/队列/线程栈等（见 {@link #threadStacks}）。 */
        public Event diagnostics(Supplier<String> diagnosticsSupplier) {
            this.diagnostics = diagnosticsSupplier;
            return this;
        }

        /** 等到条件成立；超时抛断言（含现场）。返回实际已等毫秒数。 */
        public long until(BooleanSupplier condition) throws InterruptedException {
            Outcome outcome = await(condition);
            if (outcome.established()) {
                return outcome.waitedMs;
            }
            throw new AssertionError("等待事件超时：" + description + "（上限 " + budgetMs + "ms）"
                    + outcome.describe() + " | " + render(diagnostics));
        }

        /** 等到条件成立，不抛断言（用于"场景是否成立"的判定）。 */
        public boolean tryUntil(BooleanSupplier condition) throws InterruptedException {
            return await(condition).established();
        }

        private Outcome await(BooleanSupplier condition) throws InterruptedException {
            long startNs = System.nanoTime();
            long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            long lastNs = startNs;
            Outcome outcome = new Outcome();
            while (true) {
                pump.run();
                outcome.rounds++;
                long now = System.nanoTime();
                if (condition.getAsBoolean()) {
                    outcome.waitedMs = TimeUnit.NANOSECONDS.toMillis(now - startNs);
                    return outcome;
                }
                if (now < lastNs) {
                    outcome.backwardJumps++;
                    outcome.maxBackwardMs = Math.max(outcome.maxBackwardMs,
                            TimeUnit.NANOSECONDS.toMillis(lastNs - now));
                }
                lastNs = now;
                if (now >= deadlineNs) {
                    outcome.waitedMs = -1L;
                    return outcome;
                }
                Thread.sleep(pollMs);
            }
        }
    }

    /** 一次等待的观测结果：既用于返回值，也用于超时信息的现场。 */
    private static final class Outcome {

        private long waitedMs = -1L;
        private int rounds;
        private int backwardJumps;
        private long maxBackwardMs;

        private boolean established() {
            return waitedMs >= 0L;
        }

        private String describe() {
            return established()
                    ? "，已等 " + waitedMs + "ms"
                    : "，已轮询 " + rounds + " 次，nanoTime 倒退 " + backwardJumps + " 次/最大 " + maxBackwardMs + "ms";
        }
    }
}
