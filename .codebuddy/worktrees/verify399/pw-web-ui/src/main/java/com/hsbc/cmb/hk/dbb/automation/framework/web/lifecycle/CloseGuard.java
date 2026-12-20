package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.core.concurrent.FrameworkThreads;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.ShutdownCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 关闭看门狗：Playwright 的 {@code close()} 无 timeout 选项（1.62.0 字节码已核实，
 * {@code Browser/BrowserContext.CloseOptions} 仅 {@code setReason}），故框架必须自行设限，
 * 防止 scenario/feature 收尾的 {@code close()} 阻塞 scenario 线程（IDE 直跑无 fork 超时兜底 → 永久卡死）。
 *
 * <p><b>语义</b>：用专属 daemon 线程执行关闭动作并 {@code join(limitMs)}；超限即放弃等待（动作仍在 daemon 上继续，
 * JVM 退出后由 Playwright driver 进程树回收兜底），并记 ERROR + 计入 {@link ShutdownCoordinator} 失败计数 ——
 * 关键是<b>绝不阻断</b>调用方线程（scenario 线程必须被释放）。</p>
 *
 * <p><b>复用边界</b>：同一套「daemon + join(limitMs) + interrupt + 失败语义」原语也用于 codegen 启动期的
 * NO_TIMEOUT 调用（{@code exposeBinding} / {@code addInitScript}）——Playwright 在这些 API 上同样把超时
 * 边界留给调用方。类名保留 CloseGuard 是因为绝大多数调用点在关闭路径；非关闭用途在 step 名里标出模块。</p>
 *
 * <p><b>不死后台线程（本次加固）</b>：超时后看门狗会<b>主动中断</b> worker（解阻塞任何可中断段）；worker 结束（正常或中断）
 * 时<b>自行从在途集合移除</b>，故后台线程<b>确定性回收、不残留</b>。对原生 CDP 调用（中断无效），worker 终将随
 * 调用方在超时路径<b>强收本线程 driver</b>（{@code BrowserCleanupImpl.forceReapThreadPlaywright}）使 {@code close()} 返回而死亡；
 * 另有 JVM 退出钩子兜底 drain，确保退出路径无泄漏。</p>
 */
public final class CloseGuard {

    private static final Logger logger = LoggerFactory.getLogger(CloseGuard.class);

    /** 单次 {@code BrowserContext.close()} 看门狗上限（毫秒）。context 关闭比 browser 轻。 */
    public static final long CONTEXT_CLOSE_LIMIT_MS = 1_500L;

    /** 单次 {@code Browser.close()} 看门狗上限（毫秒）。正常为毫秒级；超限即放弃等待 + 记失败。 */
    public static final long BROWSER_CLOSE_LIMIT_MS = 3_000L;

    /** 单次 {@code Page.close()} 看门狗上限（毫秒）。 */
    public static final long PAGE_CLOSE_LIMIT_MS = 1_000L;

    /** 收尾期轻量往返（cookies / newContext 探测）看门狗上限（毫秒）。 */
    public static final long ABSORB_OP_LIMIT_MS = 2_000L;

    /** 超时后强关本线程 Playwright driver 的兜底上限（毫秒）。 */
    public static final long FORCE_REAP_LIMIT_MS = 2_000L;

    /** codegen 启动期 NO_TIMEOUT 调用（exposeBinding / addInitScript）的等待上限（毫秒）。 */
    public static final long CODEGEN_SETUP_LIMIT_MS = 2_000L;

    /**
     * 在途 worker 线程跟踪：仅用于确定性回收与可观测性，杜绝"超时后后台线程放任不管"成为泄漏。
     * 手动 {@code add}（启动）/ {@code remove}（{@code finally} 正常结束或被中断后结束），故用强引用并发 Set
     * （非弱引用——我们需要确定性移除，弱引用会延迟回收、不利于断言无泄漏）。
     */
    private static final Set<Thread> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    /** 关机钩子只注册一次。 */
    private static final AtomicBoolean HOOK_REGISTERED = new AtomicBoolean(false);

    private CloseGuard() {
    }

    static {
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(
                        //  角色 = 诊断：JVM 关闭序列会 join 该钩子，daemon 属性不影响其执行。
                        FrameworkThreads.newThread("close-guard-shutdown-drain",
                                CloseGuard::drainInFlight, FrameworkThreads.Role.DIAGNOSTIC));
            } catch (IllegalStateException e) {
                // JVM 已处于关闭序列，忽略
                logger.debug("[close-guard] shutdown hook registration skipped (JVM already shutting down)");
            }
        }
    }

    /**
     * 有界执行结果（不外露内部 Throwable 引用，仅暴露消息，规避 EI_EXPOSE_REP）。
     */
    public static final class Result {
        private final boolean completed;
        private final String errorMessage;

        Result(boolean completed, Throwable error) {
            this.completed = completed;
            this.errorMessage = error == null ? null : error.getMessage();
        }

        public boolean completed() {
            return completed;
        }

        public boolean hasError() {
            return errorMessage != null;
        }

        public String errorMessage() {
            return errorMessage;
        }
    }

    /**
     * 有界执行一次关闭动作，返回完成结果与异常（超时自动记 ERROR + 失败计数）。
     *
     * @param step     可定位的动作名（用于日志与失败计数）
     * @param action   关闭动作
     * @param limitMs  等待上限（毫秒）
     * @return 结果（completed=false 表示超时放弃；error 为动作内部抛出的异常）
     */
    public static Result runBoundedCapture(String step, Runnable action, long limitMs) {
        return runBoundedCapture(step, action, limitMs, true);
    }

    /**
     * 有界执行一次关闭动作，返回完成结果与异常。
     *
     * <p><b>超时记账开关（2026-10-11，browser-close 根治）</b>：{@code recordFailureOnTimeout=false}
     * 时超时<b>不</b>自动记 {@link ShutdownCoordinator} 失败 —— 由调用方在超时路径执行补偿
     * （如强收 driver 使浏览器进程确定性回收）并自行决定记账语义：
     * 补偿成功 → WARN（超时已发生但资源已回收，不判定失败）；补偿失败 → 调用方记 ERROR。
     * 默认 {@code true} 保持既有行为零变更。</p>
     *
     * @param step                    可定位的动作名（用于日志与失败计数）
     * @param action                  关闭动作
     * @param limitMs                 等待上限（毫秒）
     * @param recordFailureOnTimeout  超时放弃时是否自动记 ShutdownCoordinator 失败
     * @return 结果（completed=false 表示超时放弃；error 为动作内部抛出的异常）
     */
    public static Result runBoundedCapture(String step, Runnable action, long limitMs,
                                           boolean recordFailureOnTimeout) {
        AtomicReference<Throwable> err = new AtomicReference<>();
        //  角色 = 承载截止时间：本线程要与调用方的有界 join 赛跑，被饿死会把"关闭超时"变成常态。
        Thread worker = FrameworkThreads.newThread("close-bounded-" + step, () -> {
            try {
                action.run();
            } catch (Throwable t) {
                err.set(t);
                logger.warn("[close-bounded] Bounded step '{}' failed (continuing): {}", step, t.getMessage());
            } finally {
                IN_FLIGHT.remove(Thread.currentThread());
            }
        }, FrameworkThreads.Role.LATENCY_CRITICAL);
        IN_FLIGHT.add(worker);
        worker.start();
        try {
            worker.join(limitMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (worker.isAlive()) {
            //  超时：主动中断 worker（尽力而为）。中断对原生 CDP 调用无效，但能解阻塞任何可中断段；
            //  原生挂死最终由调用方在超时路径强收 driver 使 close() 返回、worker 自然死亡并自行移除。
            //  无论哪种，worker 终将结束、不会残留到 JVM 退出之后（另有 shutdown hook 兜底 drain）。
            worker.interrupt();
            if (recordFailureOnTimeout) {
                ShutdownCoordinator.recordFailure(step + " exceeded " + limitMs + "ms and was abandoned "
                        + "(Playwright close() has no timeout option; worker interrupted and will be reclaimed)", null);
            }
            return new Result(false, null);
        }
        return new Result(true, err.get());
    }

    /** 有界执行的布尔便捷方法（仅关心是否按时完成）。 */
    public static boolean runBounded(String step, Runnable action, long limitMs) {
        return runBoundedCapture(step, action, limitMs).completed();
    }

    /**
     * 尽力关闭一个资源：<b>不让收尾失败升级为用例失败，但也不静默吞掉</b>。
     *
     * <p>用于「收尾失败不应改变结论」的通道（靶场通道、IDE 桥接通道）：那里的
     * {@code close()} 常因对端已失效而抛异常，把它变成用例失败会污染结论；但完全不记又会
     * 让「资源没关掉」彻底不可见——这正是 D7-3 禁止空 catch 的原因。因此这里记 WARN，
     * 与 {@link #runBoundedCapture} 的「失败可见、调用方不被拖住」保持同一取向。</p>
     *
     * <p><b>Error 不吞</b>：{@code Error} 是 JVM 级故障（OOM / LinkageError），收尾路径没有能力
     * 把它变成一条 WARN 后继续跑——那只会让真正的故障更晚才暴露。</p>
     *
     * @param step     可定位的资源名（进入日志，便于区分是哪一次收尾）
     * @param resource 待关闭资源；{@code null} 直接返回（收尾路径常见）
     */
    public static void closeQuietly(String step, AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            logger.warn("[close] Best-effort close of '{}' failed (ignored): {}", step, e.toString());
        }
    }

    /** 当前仍在后台执行的 worker 线程数（可观测性 + 单测断言"无线程泄漏"）。 */
    public static int inFlightCount() {
        return IN_FLIGHT.size();
    }

    /**
     * JVM 关闭前尽力中断并 join 所有仍存活的 worker（防御性兜底，保证退出路径无残留线程）。
     * 原生挂死且 driver 未被回收的 worker 此处只会等待 {@link #FORCE_REAP_LIMIT_MS} 后放弃，
     * 不无限阻塞 JVM 退出。
     */
    private static void drainInFlight() {
        for (Thread t : new ArrayList<>(IN_FLIGHT)) {
            if (t.isAlive()) {
                t.interrupt();
                try {
                    t.join(FORCE_REAP_LIMIT_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
