package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.exec.RouteDelayScheduler;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.FrameworkSourceScan;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 路由模块的线程优先级策略守卫（框架底座，2026-11-29）。
 *
 * <p><b>为什么需要</b>：{@code route-delay} 与 {@code route-driver} 承载全部"到点执行"语义，
 * 曾按 {@code NORM_PRIORITY - 1} 运行（无设计记录）。降级后它们在 CPU 争用时被排到队尾，
 * "到点未执行"于是被误判为语义缺陷。本测试把"承载截止时间的线程必须 normal 优先级"锁在
 * <b>真实线程</b>上（而不只是断言枚举），并配合源码形态守卫防止重新手写降级。</p>
 *
 * <p>全程事件驱动（latch / 有界等待），不使用固定墙钟睡眠。</p>
 */
public class ThreadPriorityPolicyTest {

    /** 必有的源文件：证明扫描根指向本模块，避免守卫静默通过。 */
    private static final String SCAN_SENTINEL = "RouteRuntimeImpl.java";

    @Test
    public void delaySchedulerThreadIsNormalPriorityDaemon() throws InterruptedException {
        CountDownLatch ran = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();

        RouteDelayScheduler.delay(0L, () -> {
            worker.set(Thread.currentThread());
            ran.countDown();
        });

        if (!ran.await(5, TimeUnit.SECONDS)) {
            fail("route-delay 任务未在界内执行（调度线程未运行或被丢弃）| backlog="
                    + RouteDelayScheduler.backlog());
        }
        assertThreadPolicy(worker.get(), RouteDelayScheduler.THREAD_NAME_PREFIX, "route-delay");
    }

    @Test
    public void driverChannelThreadIsNormalPriorityDaemon() {
        GuardedDriverCallImpl channel = new GuardedDriverCallImpl();
        try {
            Thread worker = channel.guarded("policy:probe", 5_000L,
                    GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, Thread::currentThread);

            assertThreadPolicy(worker, "route-driver", "route-driver");
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    public void priorityIsOnlyDecidedByPolicyClass() {
        FrameworkSourceScan.assertPriorityOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }

    @Test
    public void timeIsOnlyReadThroughPolicyClass() {
        FrameworkSourceScan.assertTimeOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }

    private static void assertThreadPolicy(Thread worker, String expectedNamePrefix, String role) {
        assertNotNull(role + " 必须在自有线程上执行", worker);
        assertTrue(role + " 线程名应以 '" + expectedNamePrefix + "' 开头，实际=" + worker.getName(),
                worker.getName().startsWith(expectedNamePrefix));
        assertTrue(role + " 必须是 daemon（不得阻止 JVM 退出）", worker.isDaemon());
        assertEquals(role + " 承载毫秒级截止时间，不得降级（Windows 上低于 normal 会被排到队尾）",
                (long) Thread.NORM_PRIORITY, (long) worker.getPriority());
    }
}
