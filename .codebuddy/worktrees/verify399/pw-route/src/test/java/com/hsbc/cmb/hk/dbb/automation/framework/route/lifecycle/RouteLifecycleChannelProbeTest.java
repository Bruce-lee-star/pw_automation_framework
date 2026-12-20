package com.hsbc.cmb.hk.dbb.automation.framework.route.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.route.RouteEngine;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.ChannelTestSupport;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits.Coverage;
import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 政策落地验收：Route 实现必须如实回答既有 SPI 信号 {@code RouteLifecycle.isConnectionUnresponsive(ctx)}，
 * 这样 web 在<b>用例起点</b>的既有恢复入口（{@code PlaywrightLifecycleBridge.recoverIfConnectionUnresponsive}）
 * 才会对"驱动信道被污染"真正生效 —— 否则该恢复对路由实现永远不触发（默认实现恒 false）。
 *
 * <p>注意：恢复动作必须是<b>换连接</b>（重建 {@code Playwright} 实例）；只重建 Context/Browser 无效，
 * 因为 Connection 属于 {@code Playwright} 实例。</p>
 *
 * <p><b>时序前提（2026-11-29 墙钟抖动治理）</b>：本用例要求"界内无回包时不可中断的在途调用<b>仍在途</b>"。
 * 若 {@code route-driver} 线程尚未把任务跑到任务体就被取消，信道会干净换线程（不会标记不可用），
 * 那是场景没成立而非契约回归。故预热驱动线程，用显式释放闩锁维持任务在途（绝不用墙钟窗口 —— 主线程
 * 被调度延迟时动作会先于超时处置自然结束），并用 {@link TestAwaits#retryScenario} 判定场景覆盖度。</p>
 */
public class RouteLifecycleChannelProbeTest {

    /** 在途调用的界内等待值（毫秒）：由显式闩锁保持任务在途，确保一定走超时处置。 */
    private static final long BOUND_MS = 50L;

    /** 场景未覆盖（动作未在超时前进入任务体）时的最大尝试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    @After
    public void cleanup() {
        GuardedDriverCallImpl.resetChannel();
        RouteEngine.shutdownAll();
    }

    @Test
    public void healthyChannelIsReportedResponsive() {
        assertFalse("信道健康 ⇒ 不得让 web 误判「连接无响应」而白付一次重建",
                new RouteLifecycleImpl().isConnectionUnresponsive(new Object()));
    }

    @Test
    public void unusableChannelIsReportedUnresponsiveSoWebRebuilds() throws Exception {
        TestAwaits.retryScenario("信道不可用 ⇒ 必须让 web 在用例起点重建",
                MAX_ATTEMPTS, ChannelTestSupport::diagnostics,
                RouteLifecycleChannelProbeTest::attemptUnusableChannelProbe);
    }

    /** 返回 {@link Coverage#NOT_COVERED} 表示动作没在超时前跑起来（场景未成立）；断言失败即真实回归。 */
    private static Coverage attemptUnusableChannelProbe(int attempt) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean entered = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(1);
        GuardedDriverCallImpl call = new GuardedDriverCallImpl();
        ChannelTestSupport.warmUpDriverThread(call);

        call.guarded("bind:stuck", BOUND_MS, GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
            entered.set(true);
            try {
                while (true) {
                    try {
                        release.await();
                        return null;
                    } catch (InterruptedException ignored) {
                        // 故意吞掉中断：模拟 native 不可中断的在途调用，直到用例显式放行
                    }
                }
            } finally {
                finished.countDown();
            }
        });

        if (!entered.get()) {
            release.countDown();
            return Coverage.NOT_COVERED; // 任务被 cancel 在 run() 之前 ⇒ 本次没有"在途调用"，场景未成立
        }
        try {
            assertTrue("信道不可用 ⇒ 必须让 web 在用例起点重建，否则卡顿会传染后续用例 | "
                            + ChannelTestSupport.diagnostics(),
                    new RouteLifecycleImpl().isConnectionUnresponsive(new Object()));

            release.countDown();
            assertTrue("在途调用应结束 | " + ChannelTestSupport.diagnostics(),
                    finished.await(5, TimeUnit.SECONDS));
            GuardedDriverCallImpl.resetChannel(); // web 换完 Playwright 实例后的等价效果

            assertFalse("复位后必须回到「可响应」，避免每次用例都重建",
                    new RouteLifecycleImpl().isConnectionUnresponsive(new Object()));
            return Coverage.COVERED;
        } finally {
            release.countDown();
            if (entered.get()) {
                ChannelTestSupport.awaitQuietly(finished);
            }
        }
    }
}
