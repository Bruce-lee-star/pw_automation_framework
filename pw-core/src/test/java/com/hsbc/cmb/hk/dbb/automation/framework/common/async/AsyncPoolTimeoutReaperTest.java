package com.hsbc.cmb.hk.dbb.automation.framework.common.async;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CT2-17 契约：超时强制取消由「单一周期裁决器」承担后，语义不得回归。
 *
 * <p>原实现每任务向 SCHEDULER 投一个哨兵，并在在途哨兵数触顶
 * （{@code ASYNC_MAX_PENDING_TIMEOUTS}）后<b>跳过投递</b> —— 即超时保护在全进程范围内静默失效。
 * 现改为「在途带超时任务登记表 + 周期裁决器」，本测试固化「超时仍会被真实
 * {@code cancel(true)} 中断」这一核心语义。</p>
 *
 * <p><b>墙钟抖动治理（2026-11-29）</b>：本用例曾偶发在 {@code started.await(10s)} 处失败
 * （现场：{@code TASK TIMEOUT ... Cancelled: true, Active: 1, Queue: 0/200}，即裁决器确实 cancel 过，
 * 但任务体从未开始）。原因是<b>场景前提</b>没成立而非契约回归：{@code runWithTimeout} 的超时从
 * <b>提交时刻</b>起算，若池工作线程的唤醒/建线程被拖后到超过 500ms，任务会在 {@code FutureTask.run()}
 * 进入任务体<b>之前</b>就被 cancel —— 此时 {@code started} 永远不会 countDown，但框架行为是正确的
 * （超时任务不执行、被取消）。故本测试：
 * <ol>
 *   <li>先<b>预热</b>池（提交一个无超时微任务并等待完成），把「建线程/JIT」的延迟移出被测窗口；</li>
 *   <li>用<b>事件</b>判定场景是否真的被覆盖（任务是否在裁决前进入任务体），未覆盖则<b>重试</b>有限次；</li>
 *   <li>保留全部语义断言：超时后被取消并结束、必须收到 {@code cancel(true)} 中断、超时计数递增。</li>
 * </ol>
 */
public class AsyncPoolTimeoutReaperTest {

    /** 被测任务的超时值（毫秒）：远小于任务体睡眠时长，确保一定走超时裁决。 */
    private static final long TASK_TIMEOUT_MS = 500L;

    /** 单次尝试内等待「任务真正进入任务体」的上限（秒）。 */
    private static final int START_WAIT_SECONDS = 15;

    /** 场景未被覆盖（任务在超时前没跑起来）时的重试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    @Test(timeout = 120_000)
    // @DisplayName: "CT2-17：超时任务必须被 cancel(true) 中断（裁决器取代哨兵后语义不回归）"
    public void timedOutTaskIsCancelled() throws Exception {
        warmUpPool();
        long timeoutCountBefore = AsyncPool.getTimeoutCount();

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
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

            if (!awaitTaskBodyEntered(started, timeoutCountBefore)) {
                // 任务在超时裁决前没被调度到任务体 ⇒ 本次尝试没有覆盖"中断运行中的任务"这一场景，换一次重来。
                continue;
            }
            assertTrue("超时后必须被取消并结束（否则超时保护形同失效）| " + poolDiagnostics(),
                    finished.await(20, TimeUnit.SECONDS));
            assertTrue("超时任务应收到 cancel(true) 的中断信号 | " + poolDiagnostics(), interrupted.get());
            // 【消除结构性竞态】裁决循环的顺序是：future.cancel(true)（任务随即在 finally 里 countDown finished）
            // → timeoutCount.incrementAndGet() 记账。故 finished 落下时计数可能尚未递增，此处做即时断言会偶发
            // 失败（本会话两次全量构建各命中一次，单测复跑恒绿）。改为有界轮询：仍证明"超时被裁决器真实裁决
            // 并记账（而非静默跳过）"，只是容忍 cancel 与记账之间的线程间可见性窗口。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (AsyncPool.getTimeoutCount() <= timeoutCountBefore && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue("超时计数应递增 -- 证明超时被裁决器真实裁决（而非静默跳过）| " + poolDiagnostics(),
                    AsyncPool.getTimeoutCount() > timeoutCountBefore);
            return;
        }
        fail("连续 " + MAX_ATTEMPTS + " 次尝试都没能在超时裁决前让任务进入任务体（池调度唤醒被拖后，"
                + "场景未被覆盖）| " + poolDiagnostics());
    }

    /**
     * 预热池：提交一个无超时微任务并等待完成，确保工作线程已存在（把建线程/JIT 延迟移出被测窗口）。
     */
    private static void warmUpPool() throws InterruptedException {
        CountDownLatch warm = new CountDownLatch(1);
        AsyncPool.run(warm::countDown);
        assertTrue("async-pool 必须可用（预热任务应在界内完成）| " + poolDiagnostics(),
                warm.await(30, TimeUnit.SECONDS));
    }

    /**
     * 等待任务真正进入任务体（{@code started} 落下）。
     *
     * @return {@code true} = 任务在被裁决前已开始（场景成立）；{@code false} = 已裁决但任务体从未执行
     *         （任务在 {@code FutureTask.run()} 入口前被 cancel）或等待超时（池不可用）
     */
    private static boolean awaitTaskBodyEntered(CountDownLatch started, long timeoutCountBefore)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (started.getCount() == 0L) {
                return true;
            }
            if (AsyncPool.getTimeoutCount() > timeoutCountBefore) {
                return false; // 已裁决但任务体仍未进入 ⇒ cancel 早于 run()，本次尝试无效
            }
            Thread.sleep(20);
        }
        return false;
    }

    /** 失败现场：池指标 + 池线程栈（区分"队列没被消费"与"任务已被取走但未进入任务体"）。 */
    private static String poolDiagnostics() {
        StringBuilder sb = new StringBuilder(AsyncPool.getStatusSnapshot());
        sb.append(" | threads=[");
        Thread.getAllStackTraces().forEach((thread, stack) -> {
            if (thread.getName().startsWith("async-pool") || thread.getName().startsWith("async-sched")) {
                sb.append(thread.getName()).append('/').append(thread.getState()).append('@');
                int frames = Math.min(5, stack.length);
                for (int i = 0; i < frames; i++) {
                    sb.append(stack[i]).append(i + 1 < frames ? " | " : "");
                }
                sb.append("; ");
            }
        });
        return sb.append(']').toString();
    }
}
