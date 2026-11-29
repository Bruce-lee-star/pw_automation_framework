package com.hsbc.cmb.hk.dbb.automation.framework.route.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 驱动信道相关用例的共用前置/现场（{@link GuardedDriverCallImpl}）。
 *
 * <p><b>为什么需要</b>（2026-11-29 墙钟抖动治理）：{@code route-driver-N} 是 {@code NORM_PRIORITY-1}
 * 的 daemon 单线程执行器，<b>首个任务</b>要先建线程才会跑。用例若用很小的界（50–100ms）断言
 * "界内无回包 ⇒ 走超时处置"，就可能被"线程还没起来"干扰，把环境慢误判成语义错。
 * 故统一：① 先用 {@link #warmUpDriverThread} 预热（建线程延迟移出被测窗口）；
 * ② 用例再判定"动作是否真的进入任务体"，未进入则声明场景未覆盖（见 {@link TestAwaits#retryScenario}）。</p>
 *
 * <p><b>@apiNote framework-internal（仅测试使用）</b>。</p>
 */
public final class ChannelTestSupport {

    private ChannelTestSupport() {
    }

    /** 预热：跑一次必然成功的守卫调用，确保该信道的驱动线程已存在（把建线程/JIT 延迟移出被测窗口）。 */
    public static void warmUpDriverThread(GuardedDriverCallImpl call) {
        call.guarded("bind:warmup", 5_000L, GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> "ok");
    }

    /** 失败现场：信道可用性 / 驱动线程代际 / 毒化复位与故障计数 / {@code route-driver-*} 线程栈。 */
    public static String diagnostics() {
        GuardedDriverCallImpl channel = GuardedDriverCallRegistry.currentChannel();
        return "channelUsable=" + (channel == null ? "n/a" : channel.isChannelUsable())
                + ", epoch=" + GuardedDriverCallImpl.driverEpochForTest()
                + ", poisonResets=" + GuardedDriverCallImpl.poisonResetCount()
                + ", channelFailures=" + GuardedDriverCallImpl.channelFailureCount()
                + ", threads=" + TestAwaits.threadStacks("route-driver");
    }

    /** 兜底放行在途动作（失败/未覆盖路径也要收尾，绝不把残留线程留给后续用例）。 */
    public static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
