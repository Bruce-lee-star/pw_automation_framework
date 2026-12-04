package com.hsbc.cmb.hk.dbb.automation.framework.web.session;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 并行语义契约（企业级期望）：<b>同一 sessionKey 严格串行、不同 sessionKey 并行</b>。
 *
 * <p>背景：并行下同一会话被两个 scenario 同时使用会互相踩踏（SSO 单会话互踢、storageState 覆写、
 * 首页/权限态交错），表现为随机 401 / 重登录失败 / 断言漂移。{@link SessionManager} 在会话读写入口
 * 按 sessionKey 加闸（{@code acquireSessionGate} / {@code releaseSessionGate}），本测试直接验证该语义。
 *
 * <p>零网络依赖：只驱动闸门本身，不创建浏览器 / 不登录。
 */
public class SessionManagerSessionGateTest {

    /**
     * 防挂死上界（<b>不参与判据</b>）：线程启动 / 闩锁等待只用「不挂死、不泄漏线程」这一个用途。
     *
     * <p>原先各处写死 2~3 秒，把 JVM <b>首次</b>触碰配置体系的冷启动成本算进了「闸门是否放行」的判定
     * （实测首次 {@code ConfigReader} / SPI 配置源初始化 0.77~1.9 秒，随机器负载漂移），
     * 表现为随机的 {@code firstIn.await(2s)} 超时假红 —— 与串行化语义无关。</p>
     */
    private static final long SAFETY_CAP_MS = 30_000L;

    /**
     * 显式开启闸门（等价于并行为真时的 auto 行为），避免依赖引擎并行开关；
     * 随后在<b>本线程</b>预热（见 {@link #warmUp()}）。
     */
    @Before
    public void enableGate() {
        System.setProperty("framework.playwright.concurrent.partition.enabled", "true");
        warmUp();
    }

    @After
    public void resetGate() {
        System.clearProperty("framework.playwright.concurrent.partition.enabled");
    }

    /** 同 sessionKey：前者未释放时，后者必须被阻塞；前者释放后立即进入。 */
    @Test
    public void sameSessionKey_isSerialized() throws Exception {
        CountDownLatch holderIn = new CountDownLatch(1);
        CountDownLatch holderRelease = new CountDownLatch(1);
        CountDownLatch waiterReady = new CountDownLatch(1);
        AtomicBoolean secondEntered = new AtomicBoolean(false);

        Thread holder = new Thread(() -> {
            SessionManager.acquireSessionGate("O63_SIT1_WP7UAT2_2");
            holderIn.countDown();                 // 确定性握手：持有者已真正持锁
            try {
                holderRelease.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                SessionManager.releaseSessionGate();
            }
        }, "gate-holder");
        holder.start();
        assertTrue("持有者应能进入闸门", holderIn.await(SAFETY_CAP_MS, TimeUnit.MILLISECONDS));

        Thread waiter = new Thread(() -> {
            waiterReady.countDown();               // 即将尝试进入临界区（使观测窗口有意义）
            SessionManager.acquireSessionGate("O63_SIT1_WP7UAT2_2");  // 同 key → 必须被阻塞
            secondEntered.set(true);
            SessionManager.releaseSessionGate();
        }, "gate-waiter");
        waiter.start();
        assertTrue("等待者应在超时前就绪", waiterReady.await(SAFETY_CAP_MS, TimeUnit.MILLISECONDS));

        // 等待方已就绪后观测其是否违规进入：不再用 sleep 猜调度（原 sleep(200) 会在等待方未调度时假通过）
        assertFalse("同一 sessionKey 必须串行：持有者未释放前，等待者不得进入", awaitTrue(secondEntered, NON_ENTRY_OBSERVE_MS));

        holderRelease.countDown();                 // 释放持有者
        waiter.join(SAFETY_CAP_MS);
        assertTrue("持有者释放后，等待者应立即进入", secondEntered.get());
        assertFalse("等待者应在持有者释放后结束", waiter.isAlive());
    }

    /** 不同 sessionKey：互不阻塞，可同时持有。 */
    @Test
    public void differentSessionKeys_runInParallel() throws Exception {
        CountDownLatch firstIn = new CountDownLatch(1);
        AtomicBoolean secondEntered = new AtomicBoolean(false);

        Thread a = new Thread(() -> {
            SessionManager.acquireSessionGate("O63_SIT1_USER_A");
            firstIn.countDown();
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                SessionManager.releaseSessionGate();
            }
        }, "gate-a");
        a.start();
        assertTrue(firstIn.await(SAFETY_CAP_MS, TimeUnit.MILLISECONDS));

        CountDownLatch bEntered = new CountDownLatch(1);
        Thread b = new Thread(() -> {
            SessionManager.acquireSessionGate("O63_SIT1_USER_B");
            secondEntered.set(true);
            bEntered.countDown();
            SessionManager.releaseSessionGate();
        }, "gate-b");
        b.start();
        assertTrue("不同 sessionKey 不应互相阻塞（应可并行进入）", bEntered.await(SAFETY_CAP_MS, TimeUnit.MILLISECONDS));
        a.join(SAFETY_CAP_MS);
    }

    /** 未持有即释放：必须为 no-op（不得虚增许可、不得抛异常）。 */
    @Test
    public void releaseWithoutAcquire_isNoOp() {
        SessionManager.releaseSessionGate();
        SessionManager.releaseSessionGate();
    }

    /**
     * 同线程重入（2026-09-28）：同一 sessionKey 在本线程重复进入闸门必须 no-op —— 既不自锁
     * （旧实现在 permits=1 公平信号量上会阻塞到 fail-closed 超时），也不虚增持有导致许可泄漏。
     */
    @Test
    public void reentrantAcquireSameThread_isNoOpAndDoesNotLeakPermit() throws Exception {
        // 用「有界 join 的独立线程」观测自锁，而不是把 max.wait.ms 改小 —— 后者会污染同 JVM 的其它测试类
        // （实测泄漏后本类 sameSessionKey_isSerialized 的等待方 300ms 就 fail-closed 而失败）。
        AtomicReference<Throwable> holderError = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            try {
                SessionManager.acquireSessionGate("O63_SIT1_REENTRANT");
                SessionManager.acquireSessionGate("O63_SIT1_REENTRANT");   // 重入：必须立即返回
                SessionManager.releaseSessionGate();                       // 释放一次即完全归还
            } catch (Throwable t) {
                holderError.set(t);
            }
        }, "reentrant-holder");
        holder.start();
        holder.join(SAFETY_CAP_MS);
        assertFalse("同线程重入必须立即返回，不得自锁（err=" + holderError.get() + "）", holder.isAlive());
        assertNull("同线程重入不得抛异常", holderError.get());

        CountDownLatch entered = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            SessionManager.acquireSessionGate("O63_SIT1_REENTRANT");
            entered.countDown();
            SessionManager.releaseSessionGate();
        }, "reentrant-checker");
        other.start();
        assertTrue("重入不得泄漏许可：其它线程应可立即进入", entered.await(SAFETY_CAP_MS, TimeUnit.MILLISECONDS));
        other.join(SAFETY_CAP_MS);
    }

    /**
     * 预热：在测试线程上先走一遍「开启判定 → 真实取闸 → 释放」，把配置体系
     * （{@code WebFrameworkConfig} / {@code ConfigReader} / SPI 配置源）与闸门静态表的
     * <b>首次</b>初始化开销移出计时窗口。
     *
     * <p>为什么必须预热：这笔开销是一次性的类初始化，落在哪个线程就由哪个线程承担。若留给被观测的
     * 工作线程，它会在 {@code countDown()} <b>之前</b>先付掉冷启动成本，使「闸门是否放行」的判定
     * 依赖机器负载 —— 这正是本类此前偶发假红的原因。预热只消除冷启动，不改变任何语义断言。</p>
     */
    private static void warmUp() {
        SessionManager.acquireSessionGate("O63_SIT1_WARMUP");
        SessionManager.releaseSessionGate();
    }

    /** 「不可进入」的观测窗口：在等待方已就绪后，持续观察其是否违规进入临界区。 */
    private static final long NON_ENTRY_OBSERVE_MS = 300L;

    /** 有界轮询等待标志变真（超时返回当前值；上界仅防挂死，不作为通过判据）。 */
    private static boolean awaitTrue(AtomicBoolean flag, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!flag.get()) {
            if (System.nanoTime() - deadline >= 0) {
                return flag.get();
            }
            Thread.sleep(5);
        }
        return true;
    }
}
