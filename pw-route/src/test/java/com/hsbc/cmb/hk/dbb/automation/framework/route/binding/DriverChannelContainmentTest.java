package com.hsbc.cmb.hk.dbb.automation.framework.route.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits.Coverage;
import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P0 验收：超时处置<b>不得在同一连接上制造"第二个消息泵"</b>。
 *
 * <p>Playwright Java 的客户端<b>没有独立读线程</b> —— 谁发起协议调用，谁就负责把消息读干净。因此判据不是
 * "有没有换线程"，而是"换线程之前，在途调用<b>是否真的结束了</b>"：
 * <ul>
 *   <li>可中断的在途调用（{@code shutdownNow} 能使其结束）⇒ 允许重建执行器（保留既有自愈语义）；</li>
 *   <li>不可中断的在途调用（native 卡死）⇒ <b>绝不新建线程</b>，只标记信道不可用 —— 否则第二个泵会错取回包，
 *       正是实测 dbb-3 中"换了线程照样卡满 30s"的成因。</li>
 * </ul>
 *
 * <p><b>时序前提（2026-11-29 墙钟抖动治理）</b>：两条判据都建立在"界内无回包时动作<b>确实还在途</b>"之上。
 * 若 {@code route-driver} 线程尚未把任务跑到任务体就被取消，终态会变成"干净换线程"，那是场景没成立。
 * 故统一预热驱动线程，并用 {@link TestAwaits#retryScenario} 声明"动作未进入任务体 ⇒ 限度内重试"。</p>
 */
public class DriverChannelContainmentTest {

    /** 在途调用的界内等待值（毫秒）：远小于动作自身的等待窗口，确保一定走超时处置。 */
    private static final long BOUND_MS = 100L;

    /** 场景未覆盖（动作未在超时前进入任务体）时的最大尝试次数。 */
    private static final int MAX_ATTEMPTS = 3;

    @After
    public void cleanup() {
        GuardedDriverCallImpl.resetChannel();
    }

    @Test
    public void stoppableInFlightCallDrainsThenResetsChannel() throws Exception {
        TestAwaits.retryScenario("可中断的在途调用 ⇒ 收尾后重建执行器 / 或显式标记不可用",
                MAX_ATTEMPTS, ChannelTestSupport::diagnostics,
                DriverChannelContainmentTest::attemptStoppableInFlightCall);
    }

    /** 返回 {@link Coverage#NOT_COVERED} 表示动作没在超时前跑起来（场景未成立）；断言失败即真实回归。 */
    private static Coverage attemptStoppableInFlightCall(int attempt) throws Exception {
        GuardedDriverCallImpl call = new GuardedDriverCallImpl();
        ChannelTestSupport.warmUpDriverThread(call);
        long resetsBefore = GuardedDriverCallImpl.poisonResetCount();
        long failuresBefore = GuardedDriverCallImpl.channelFailureCount();
        AtomicBoolean entered = new AtomicBoolean(false);
        CountDownLatch release = new CountDownLatch(1);

        try {
            Object first = call.guarded("bind:stoppable", BOUND_MS,
                    GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
                        entered.set(true);
                        // 让驱动侧调用「界内不返回」以触发放弃等待。await 的布尔返回值本用例无断言需求，
                        // 但必须消费（SpotBugs RV_RETURN_VALUE_IGNORED）；返回的字符串同样不会被观测
                        // （调用已被 WARN_AND_ABANDON 放弃）。
                        boolean releasedWithinWindow = release.await(5, TimeUnit.SECONDS);
                        return releasedWithinWindow ? "released" : "late";
                    });
            if (!entered.get()) {
                return Coverage.NOT_COVERED; // 任务被 cancel 在 run() 之前 ⇒ 没有"在途调用"，场景未成立
            }

            assertNull("界内无回包 ⇒ 放弃等待并降级", first);
            assertEquals("信道故障计数必须 +1", failuresBefore + 1, GuardedDriverCallImpl.channelFailureCount());
            // C（2026-10-09）：原断言要求"被中断的在途调用在 POISON_DRAIN_MS(1s) 内收尾"，高负载下会走到
            // 相反分支（1s 内未收尾 ⇒ 信道标记 UNUSABLE），把"机器慢"误判成语义错。改为**有界收敛等待**并
            // 接受两种确定终态之一 —— 契约不变，仍是"绝不留下残留泵"：
            //   ① 自愈：换干净驱动线程（poisonReset 计数 +1）且信道可确证可用；
            //   ② 显式：信道被标记不可用（不再新建驱动线程，正是"第二个消息泵偷 ack"的防线）。
            TestAwaits.event("超时处置收敛为两种确定终态之一（自愈复位 / 显式标记不可用）")
                    .diagnostics(ChannelTestSupport::diagnostics)
                    .until(() -> GuardedDriverCallImpl.poisonResetCount() > resetsBefore
                            || !call.isChannelUsable());
            if (GuardedDriverCallImpl.poisonResetCount() > resetsBefore) {
                assertTrue("在途调用已收尾 ⇒ 信道可确证可用", call.isChannelUsable());
                assertEquals("恢复后调用必须正常返回", "ok",
                        call.guarded("bind:after", 5_000L, GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> "ok"));
            } else {
                assertTrue("未在窗口内收尾 ⇒ 必须显式标记信道不可用（绝不留下残留泵）", !call.isChannelUsable());
            }
            return Coverage.COVERED;
        } finally {
            release.countDown();
        }
    }

    @Test
    public void unstoppableInFlightCallIsNotBypassedByANewThread() throws Exception {
        TestAwaits.retryScenario("不可中断的在途调用 ⇒ 绝不另起线程绕过",
                MAX_ATTEMPTS, ChannelTestSupport::diagnostics,
                DriverChannelContainmentTest::attemptUnstoppableInFlightCall);
    }

    private static Coverage attemptUnstoppableInFlightCall(int attempt) throws Exception {
        GuardedDriverCallImpl call = new GuardedDriverCallImpl();
        ChannelTestSupport.warmUpDriverThread(call);
        int epochBefore = GuardedDriverCallImpl.driverEpochForTest();
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicBoolean entered = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(1);

        try {
            Object first = call.guarded("bind:stuck", BOUND_MS,
                    GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> {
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
                            return "finally";
                        } finally {
                            finished.countDown();
                        }
                    });
            if (!entered.get()) {
                return Coverage.NOT_COVERED; // 同上：动作未跑起来 ⇒ 本次没有"在途调用"，场景未成立
            }

            assertNull("界内无回包 ⇒ 降级返回 null", first);
            assertFalse("在途调用未收尾 ⇒ 信道必须标记不可用", call.isChannelUsable());
            assertEquals("未确认收尾时绝不新建驱动线程（否则同一连接出现第二个消息泵）",
                    epochBefore, GuardedDriverCallImpl.driverEpochForTest());

            // 关键判别：信道不可用期间，新调用**不得**被绕过到新线程上成功执行（那正是被取代的旧行为）
            Object second = call.guarded("bind:while-stuck", 200L,
                    GuardedDriverCall.OnTimeout.WARN_AND_ABANDON, () -> "ok");
            assertNull("信道不可用期间新调用只能降级，不得另起线程执行", second);
            assertEquals("降级期间同样不得新建线程", epochBefore, GuardedDriverCallImpl.driverEpochForTest());

            stop.set(true);
            assertTrue("在途调用应结束 | " + ChannelTestSupport.diagnostics(),
                    finished.await(5, TimeUnit.SECONDS));
            GuardedDriverCallImpl.resetChannel();
            assertTrue("显式复位（调用方已换连接）后信道恢复可用", call.isChannelUsable());
            return Coverage.COVERED;
        } finally {
            stop.set(true);
            if (entered.get()) {
                ChannelTestSupport.awaitQuietly(finished);
            }
        }
    }
}
