package com.hsbc.cmb.hk.dbb.automation.framework.common.async;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits.Coverage;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertTrue;

/**
 * CT2-17 契约：超时强制取消由「单一周期裁决器」承担后，语义不得回归。
 *
 * <p>原实现每任务向 SCHEDULER 投一个哨兵，并在在途哨兵数触顶
 * （{@code ASYNC_MAX_PENDING_TIMEOUTS}）后<b>跳过投递</b> —— 即超时保护在全进程范围内静默失效。
 * 现改为「在途带超时任务登记表 + 周期裁决器」，本测试固化「超时仍会被真实
 * {@code cancel(true)} 中断」这一核心语义。</p>
 *
 * <p><b>时序前提（2026-11-29 墙钟抖动治理）</b>：{@code runWithTimeout} 的超时从<b>提交时刻</b>起算，
 * 若池工作线程的唤醒/建线程被拖后到超过 {@link #TASK_TIMEOUT_MS}，任务会在 {@code FutureTask.run()}
 * 进入任务体<b>之前</b>就被 cancel —— 此时任务体永不执行（框架行为正确），用例若直接断言
 * 「任务一定跑起来并收到中断」就会把"环境没让场景成立"误判成契约回归。
 * 故这里：①先预热池，把建线程/JIT 移出被测窗口；②用 {@link TestAwaits#retryScenario} 声明
 * 「任务未在裁决前进入任务体 ⇒ 本次未覆盖场景 ⇒ 限度内重试」，而三条语义断言本身不做任何放宽。</p>
 */
public class AsyncPoolTimeoutReaperTest {

    /** 被测任务的超时值（毫秒）：远小于任务体睡眠时长，确保一定走超时裁决。 */
    private static final long TASK_TIMEOUT_MS = 500L;

    /** 单次尝试内等待「任务真正进入任务体」的上限（毫秒）。 */
    private static final long START_WAIT_MS = 15_000L;

    /** 场景未被覆盖（任务在超时前没跑起来）时的最大尝试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    @Test(timeout = 120_000)
    // @DisplayName: "CT2-17：超时任务必须被 cancel(true) 中断（裁决器取代哨兵后语义不回归）"
    public void timedOutTaskIsCancelled() throws Exception {
        warmUpPool();
        TestAwaits.retryScenario("超时任务被 cancel(true) 中断（任务须在裁决前进入任务体）",
                MAX_ATTEMPTS, AsyncPoolTimeoutReaperTest::poolDiagnostics,
                AsyncPoolTimeoutReaperTest::attemptTimedOutTaskIsCancelled);
    }

    /** 一次尝试：返回 {@link Coverage#NOT_COVERED} 表示任务体没跑起来（裁决先到），其余断言失败即为真实回归。 */
    private static Coverage attemptTimedOutTaskIsCancelled(int attempt) throws Exception {
        long timeoutCountBefore = AsyncPool.getTimeoutCount();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);

        AsyncPool.runWithTimeout(() -> {
            started.countDown();
            try {
                // 模拟卡死任务：只对中断有反应
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
        }, TASK_TIMEOUT_MS);

        // 场景是否成立：任务在裁决前进入任务体（裁决先到 ⇒ cancel 早于 run()，任务体永不执行）
        TestAwaits.event("任务在超时裁决前进入任务体")
                .atMost(START_WAIT_MS)
                .diagnostics(AsyncPoolTimeoutReaperTest::poolDiagnostics)
                .tryUntil(() -> started.getCount() == 0L || AsyncPool.getTimeoutCount() > timeoutCountBefore);
        if (started.getCount() > 0L) {
            return Coverage.NOT_COVERED;
        }
        assertTrue("超时后必须被取消并结束（否则超时保护形同失效）| " + poolDiagnostics(),
                finished.await(20, TimeUnit.SECONDS));
        assertTrue("超时任务应收到 cancel(true) 的中断信号 | " + poolDiagnostics(), interrupted.get());
        // 【消除结构性竞态】裁决循环的顺序是：future.cancel(true)（任务随即在 finally 里 countDown finished）
        // → timeoutCount.incrementAndGet() 记账。故 finished 落下时计数可能尚未递增，此处做即时断言会偶发
        // 失败（本会话两次全量构建各命中一次，单测复跑恒绿）。改为有界事件等待：仍证明"超时被裁决器真实裁决
        // 并记账（而非静默跳过）"，只是容忍 cancel 与记账之间的线程间可见性窗口。
        TestAwaits.event("裁决器记账（timeoutCount 递增）")
                .atMost(10_000L)
                .diagnostics(AsyncPoolTimeoutReaperTest::poolDiagnostics)
                .until(() -> AsyncPool.getTimeoutCount() > timeoutCountBefore);
        return Coverage.COVERED;
    }

    /** 预热池：提交一个无超时微任务并等待完成，确保工作线程已存在（把建线程/JIT 延迟移出被测窗口）。 */
    private static void warmUpPool() throws InterruptedException {
        CountDownLatch warm = new CountDownLatch(1);
        AsyncPool.run(warm::countDown);
        assertTrue("async-pool 必须可用（预热任务应在界内完成）| " + poolDiagnostics(),
                warm.await(TestAwaits.FAILURE_DETECTOR_MS, TimeUnit.MILLISECONDS));
    }

    /** 失败现场：池指标 + 池线程栈（区分"队列没被消费"与"任务已被取走但未进入任务体"）。 */
    private static String poolDiagnostics() {
        return AsyncPool.getStatusSnapshot()
                + " | threads=" + TestAwaits.threadStacks("async-pool", "async-sched");
    }
}
