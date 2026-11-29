package com.hsbc.cmb.hk.dbb.automation.framework.core.concurrent;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.FrameworkSourceScan;
import org.junit.Test;

import java.util.concurrent.ThreadFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * {@link FrameworkThreads} 的角色契约：角色 → 优先级是策略的唯一真值，改错了必须在这里失败。
 */
public class FrameworkThreadsTest {

    @Test
    public void rolesMapToPriority() {
        assertEquals("承载截止时间的线程不得降级：Windows 上低于 normal 会被排到 other 线程之后",
                (long) Thread.NORM_PRIORITY, (long) FrameworkThreads.Role.LATENCY_CRITICAL.priority());
        assertEquals("唯一允许降级的角色",
                (long) (Thread.NORM_PRIORITY - 1), (long) FrameworkThreads.Role.BEST_EFFORT.priority());
        assertEquals("被饿死的看门狗抓不到线程栈",
                (long) Thread.NORM_PRIORITY, (long) FrameworkThreads.Role.DIAGNOSTIC.priority());
    }

    @Test
    public void factoryAppliesNameDaemonAndPriority() {
        ThreadFactory factory = FrameworkThreads.factory("probe-pool", FrameworkThreads.Role.BEST_EFFORT);
        Thread thread = factory.newThread(() -> { });

        assertEquals("probe-pool", thread.getName());
        assertTrue("框架线程一律 daemon，绝不阻止 JVM 退出", thread.isDaemon());
        assertEquals((long) (Thread.NORM_PRIORITY - 1), (long) thread.getPriority());
    }

    @Test
    public void sequencedNamesIncrementFromOne() {
        ThreadFactory factory = FrameworkThreads.sequenced("probe-seq", FrameworkThreads.Role.LATENCY_CRITICAL);

        assertEquals("probe-seq-1", factory.newThread(() -> { }).getName());
        assertEquals("probe-seq-2", factory.newThread(() -> { }).getName());
        assertEquals((long) Thread.NORM_PRIORITY, (long) factory.newThread(() -> { }).getPriority());
    }

    @Test
    public void uncaughtExceptionDoesNotLeaveThreadAlive() throws InterruptedException {
        Thread thread = FrameworkThreads.factory("probe-ueh", FrameworkThreads.Role.DIAGNOSTIC)
                .newThread(() -> {
                    throw new IllegalStateException("probe");
                });

        assertNotSame("必须由框架接管未捕获异常（默认只打 stderr，框架日志出口是 SLF4J）",
                Thread.getDefaultUncaughtExceptionHandler(), thread.getUncaughtExceptionHandler());

        thread.start();
        thread.join();
        assertFalse("处理器不得吞掉线程终止", thread.isAlive());
    }

    @Test
    public void priorityIsOnlyDecidedByPolicyClass() {
        FrameworkSourceScan.assertPriorityOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), FrameworkSourceScan.THREAD_POLICY_CLASS);
    }

    @Test
    public void timeIsOnlyReadThroughPolicyClass() {
        FrameworkSourceScan.assertTimeOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), FrameworkSourceScan.THREAD_POLICY_CLASS);
    }
}
