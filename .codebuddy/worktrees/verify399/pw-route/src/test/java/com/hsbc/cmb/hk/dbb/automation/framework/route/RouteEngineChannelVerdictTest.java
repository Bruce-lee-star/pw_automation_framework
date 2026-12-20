package com.hsbc.cmb.hk.dbb.automation.framework.route;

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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 用例边界"信道体检"显式入口的验收（2026-09-29 政策落地）。
 *
 * <p>被固化的政策：<b>不是每用例都重建 {@code Playwright} 实例</b>，而是
 * "信道被确证不可继续时才重建"。本测试证明该判定可由代码给出，且换完连接（回调
 * {@link RouteEngine#resetDriverChannel()}）后判定会自动回到可复用。
 *
 * <p><b>时序前提（2026-11-29 墙钟抖动治理）</b>：超时处置的前提是"界内无回包时，动作<b>确实还在途</b>"。
 * 若 {@code route-driver} 线程尚未把任务跑到任务体就被 {@code shutdownNow()} 取消，
 * 信道会干净地换线程（判定回到可复用）——那不是契约回归，而是场景没成立。
 * 故本测试预热驱动线程，并用 {@link TestAwaits#retryScenario} 声明"动作未进入任务体 ⇒ 限度内重试"。</p>
 */
public class RouteEngineChannelVerdictTest {

    /** 在途调用的界内等待值（毫秒）：远小于动作自身 2s 的不可中断窗口，确保一定走超时处置。 */
    private static final long BOUND_MS = 50L;

    /** 场景未覆盖（动作未在超时前进入任务体）时的最大尝试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    @After
    public void cleanup() {
        GuardedDriverCallImpl.resetChannel();
        RouteEngine.shutdownAll();
    }

    @Test
    public void cleanChannelIsReusableForNextCase() {
        assertEquals("常规情况下必须判定为可复用（不得逼着调用方每用例重建实例）",
                RouteEngine.ChannelVerdict.REUSABLE, RouteEngine.channelVerdictForNewCase());
    }

    @Test
    public void unstoppableInFlightCallForcesSessionRebuild() throws Exception {
        TestAwaits.retryScenario("在途调用未收尾 ⇒ 必须判定为需要重建会话",
                MAX_ATTEMPTS, ChannelTestSupport::diagnostics,
                RouteEngineChannelVerdictTest::attemptUnstoppableInFlightCall);
    }

    /** 返回 {@link Coverage#NOT_COVERED} 表示动作没在超时前跑起来（场景未成立）；断言失败即真实回归。 */
    private static Coverage attemptUnstoppableInFlightCall(int attempt) throws Exception {
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicBoolean entered = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(1);
        GuardedDriverCallImpl call = new GuardedDriverCallImpl();
        ChannelTestSupport.warmUpDriverThread(call);

        call.guarded("bind:stuck", BOUND_MS, GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
            entered.set(true);
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!stop.get() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(20L);
                    } catch (InterruptedException ignored) {
                        // 故意吞掉中断：模拟 native 不可中断的在途调用
                    }
                }
                return null;
            } finally {
                finished.countDown();
            }
        });

        if (!entered.get()) {
            stop.set(true);
            return Coverage.NOT_COVERED; // 任务被 cancel 在 run() 之前 ⇒ 本次没有"在途调用"，场景未成立
        }
        assertEquals("在途调用未收尾 ⇒ 必须判定为需要重建会话（唯一能复位信道的手段）",
                RouteEngine.ChannelVerdict.REBUILD_SESSION_REQUIRED, RouteEngine.channelVerdictForNewCase());

        stop.set(true);
        assertTrue("在途调用应结束 | " + ChannelTestSupport.diagnostics(),
                finished.await(5, TimeUnit.SECONDS));
        RouteEngine.resetDriverChannel(); // 会话层换完 Playwright 实例后的回调

        assertEquals("换完连接并回调后，判定必须回到可复用",
                RouteEngine.ChannelVerdict.REUSABLE, RouteEngine.channelVerdictForNewCase());
        return Coverage.COVERED;
    }
}
