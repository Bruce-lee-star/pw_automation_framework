package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 取消收口车道的契约：串行、有界等待、关闭后按"车道是否已终止"决定能否接手、关闭后不留线程。
 *
 * <p>这四条各自对应一个真实缺口：并发驱动同一 page、worker 被无界钉死、
 * 关闭窗口里不看线程状态就退回调用线程、每次取消都新建线程而无法结算归属。</p>
 */
public class SessionCleanupLaneTest {

    private static PrintStream errStream(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8);
    }

    private static SessionCleanupLane newLane() {
        return new SessionCleanupLane(errStream(new ByteArrayOutputStream()), new McpMetrics());
    }

    @Test
    public void tasksRunOneAtATimeInSubmissionOrder() throws Exception {
        SessionCleanupLane lane = newLane();
        List<String> started = new CopyOnWriteArrayList<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        try {
            lane.submitAndWait(() -> {
                started.add("first");
                firstStarted.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 50L);
            assertTrue("第一个任务必须已经开始", firstStarted.await(5, TimeUnit.SECONDS));
            //  第二个任务在第一个跑完前不该开始：车道串行是"同一 page 单线程驱动"的前提。
            assertFalse("车道不得并行执行收口", lane.submitAndWait(() -> {
                started.add("second");
            }, 200L));
            releaseFirst.countDown();
            assertTrue("释放后第二个任务必须完成", lane.submitAndWait(() -> {
                started.add("released");
            }, 5_000L));
            assertEquals(List.of("first", "second", "released"), started);
        } finally {
            releaseFirst.countDown();
            lane.close();
        }
    }

    @Test
    public void submitAndWaitReportsTimeoutInsteadOfBlockingForever() {
        SessionCleanupLane lane = newLane();
        try {
            long start = System.nanoTime();
            boolean finished = lane.submitAndWait(() -> {
                try {
                    Thread.sleep(2_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 100L);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse("超出预算必须返回 false，交给调用方置毒", finished);
            assertTrue("等待必须有界，实测 " + elapsedMs + "ms", elapsedMs < 1_500L);
        } finally {
            lane.close();
        }
    }

    @Test
    public void submittingAfterCloseRunsTheCleanupOnTheCallerOnceTheLaneIsGone() {
        SessionCleanupLane lane = newLane();
        lane.close();
        assertTrue("前提：close 之后车道线程必须已经退出", lane.terminated());
        AtomicReference<String> runner = new AtomicReference<>();
        boolean finished = lane.submitAndWait(
                () -> runner.set(Thread.currentThread().getName()), 500L);
        //  终止之后没有第二个线程在碰 page，这里必须接手：否则被放弃的 page 永远关不掉。
        assertTrue("车道已终止时收口不能丢", finished);
        assertEquals("车道已终止时由调用线程执行",
                Thread.currentThread().getName(), runner.get());
    }

    @Test
    public void closeLeavesNoLiveThread() {
        SessionCleanupLane lane = newLane();
        Thread worker = lane.thread();
        assertTrue("车道线程必须在构造后运行", worker.isAlive());
        lane.close();
        assertFalse("close 之后不得残留车道线程", worker.isAlive());
    }

    @Test
    public void closeEnqueuesPoisonAndTerminatesWhenCallerIsInterrupted() throws Exception {
        SessionCleanupLane lane = newLane();
        Thread worker = lane.thread();
        try {
            //  调用线程已带中断标志：put(POISON) 会立刻抛 InterruptedException，
            //  修复前毒丸因此没入队，daemon worker 在 tasks.take() 上永久等待。
            Thread.currentThread().interrupt();
            lane.close();
            assertTrue("中断标志不得阻止毒丸入队，车道必须终止", lane.terminated());
            assertFalse("close 之后不得残留仍在 take() 上等待的 worker", worker.isAlive());
        } finally {
            Thread.interrupted(); // 清掉本用例置位的中断标志，避免污染同线程后续用例
        }
    }

    @Test
    public void closePreservesCallerInterruptFlagAfterPoisonEnqueue() {
        SessionCleanupLane lane = newLane();
        try {
            Thread.currentThread().interrupt();
            lane.close();
            assertTrue("close 收口后必须恢复调用线程的中断标志（中断语义不能丢）",
                    Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void closeNeverStrandsAConcurrentSubmission() throws Exception {
        for (int i = 0; i < 200; i++) {
            SessionCleanupLane lane = newLane();
            AtomicInteger ran = new AtomicInteger();
            AtomicBoolean finished = new AtomicBoolean(false);
            CountDownLatch start = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                lane.close();
            });
            Thread submitter = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                finished.set(lane.submitAndWait(ran::incrementAndGet, 1_500L));
            });

            closer.start();
            submitter.start();
            start.countDown();
            closer.join(3_000L);
            submitter.join(3_000L);

            assertFalse("第 " + i + " 轮：closer 必须结束", closer.isAlive());
            assertFalse("第 " + i + " 轮：submitter 必须结束", submitter.isAlive());
            assertTrue("第 " + i + " 轮：关闭竞态不得让提交方超时", finished.get());
            assertEquals("第 " + i + " 轮：收口任务必须恰好执行一次", 1, ran.get());
        }
    }
}