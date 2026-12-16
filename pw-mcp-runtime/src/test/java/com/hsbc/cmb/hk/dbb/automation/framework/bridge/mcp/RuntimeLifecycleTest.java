package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@link RuntimeLifecycle} 的契约：状态机单向、关停链按 order 执行、单阶段超时不拖累后续阶段。
 */
public class RuntimeLifecycleTest {

    private PrintStream err() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    @Test
    public void statusMovesForwardAndCloseIsIdempotent() {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        assertEquals(RuntimeLifecycle.Status.NEW, lifecycle.status());
        lifecycle.start();
        assertEquals(RuntimeLifecycle.Status.RUNNING, lifecycle.status());

        CountDownLatch ran = new CountDownLatch(1);
        lifecycle.onClose(10, "only", 1_000L, ran::countDown);

        lifecycle.shutdown();
        assertEquals(RuntimeLifecycle.Status.STOPPED, lifecycle.status());
        assertEquals("stage must have run", 0L, ran.getCount());

        //  第二次关闭不能重跑关停链：否则 close() 里的 force/删除会被执行两遍。
        lifecycle.shutdown();
        lifecycle.close();
        assertEquals(RuntimeLifecycle.Status.STOPPED, lifecycle.status());
    }

    @Test
    public void stagesRunInOrderNotRegistrationOrder() {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        lifecycle.start();
        List<String> order = new CopyOnWriteArrayList<>();
        lifecycle.onClose(30, "third", 1_000L, () -> order.add("third"));
        lifecycle.onClose(10, "first", 1_000L, () -> order.add("first"));
        lifecycle.onClose(20, "second", 1_000L, () -> order.add("second"));

        lifecycle.shutdown();

        assertEquals(List.of("first", "second", "third"), order);
    }

    @Test
    public void stuckStageIsBoundedAndLaterStagesStillRun() throws Exception {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        lifecycle.start();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch laterRan = new CountDownLatch(1);
        lifecycle.onClose(10, "stuck", 200L, () -> {
            try {
                release.await(5L, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        lifecycle.onClose(20, "later", 1_000L, laterRan::countDown);

        long start = System.nanoTime();
        lifecycle.shutdown();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue("later stage must run despite the stuck one", laterRan.await(1L, TimeUnit.SECONDS));
        assertTrue("shutdown must not wait for the stuck stage: " + elapsedMillis + "ms", elapsedMillis < 3_000L);
        release.countDown();
    }

    @Test
    public void ownedAliveCountsOnlyLiveThreads() throws Exception {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        lifecycle.start();
        Thread done = lifecycle.own(new Thread(() -> { }, "owned-done"));
        done.start();
        done.join(2_000L);
        Thread alive = lifecycle.own(new Thread(() -> {
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "owned-alive"));
        alive.start();
        try {
            assertEquals("only the running thread counts", 1, lifecycle.ownedAlive());
        } finally {
            alive.interrupt();
            alive.join(2_000L);
        }
        assertEquals("no owned thread may survive", 0, lifecycle.ownedAlive());
    }

    @Test
    public void terminatedThreadsAreNotRetained() throws Exception {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        lifecycle.start();
        for (int i = 0; i < 200; i++) {
            Thread thread = new Thread(() -> { }, "owned-cycle-" + i);
            thread.start();
            thread.join(2_000L);
            lifecycle.own(thread);
        }
        //  每次工具调用都会登记一条 pump 线程。若登记只增不减，这个数就等于调用次数，
        //  并把线程闭包里的入站队列一起钉在堆上——长会话会线性涨。
        assertTrue("terminated registrations must not accumulate, got " + lifecycle.ownedRegistered(),
                lifecycle.ownedRegistered() <= 2);
    }

    @Test
    public void stageCannotBeAddedAfterShutdownStarted() {
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("t", err());
        lifecycle.start();
        lifecycle.shutdown();
        assertThrows(IllegalStateException.class,
                () -> lifecycle.onClose(50, "late", 100L, () -> { }));
    }
}