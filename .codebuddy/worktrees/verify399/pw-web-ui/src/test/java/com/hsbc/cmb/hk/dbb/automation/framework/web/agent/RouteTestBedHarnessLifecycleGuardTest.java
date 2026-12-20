package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.microsoft.playwright.BrowserType;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

/**
 * 靶场会话生命周期护栏：覆盖“启动被打断”的两条语义，之前只有代码审查、没有用例。
 *
 * <p>两条护栏都属于“错一次就等于线程/进程泄漏”的路径：</p>
 * <ol>
 *   <li><b>启动中被 {@code closeAll}</b>：不得把已经被关停的资源登记进 {@code open}，
 *       必须显式失败（{@code IllegalStateException}），并且关停动作本身不能被启动阻塞；</li>
 *   <li><b>启动中有 {@code release}</b>：最后一个旧通道释放时 {@code open} 为空，
 *       但另一个会话正在启动——此时不得把 Playwright 实例关掉，否则新会话拿到的是个死实例。</li>
 * </ol>
 *
 * <p>确定性靠 {@link RouteTestBedHarness#LaunchGate}：闸门卡在“资源就绪、尚未登记”这一刻，
 * 让关停/释放精确落在启动中间，而不是靠 sleep 赌时序。</p>
 */
public class RouteTestBedHarnessLifecycleGuardTest {

    private static final long AWAIT_SECONDS = 30L;

    private static String fixtureUrl() {
        return TestBedFixtureSupport.url(RouteTestBedHarnessLifecycleGuardTest.class,
                "/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/popup-harness.html");
    }

    @Test
    public void closeAllDuringLaunchFailsTheAcquireAndLeavesNoDeadSession() throws Exception {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge 才能跑真实启动", options != null);
        CountDownLatch launching = new CountDownLatch(1);
        CountDownLatch gateOpen = new CountDownLatch(1);
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options, () -> {
            launching.countDown();
            awaitQuietly(gateOpen);
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<BrowserCommandChannel> abandoned = pool.submit(() -> harness.acquire(fixtureUrl()));
            assertTrue("启动必须走到闸门（资源已就绪、尚未登记）",
                    launching.await(AWAIT_SECONDS, TimeUnit.SECONDS));

            long startNanos = System.nanoTime();
            harness.closeAll();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            //  判据是“关停能在启动完成之前返回”，而不是某个毫秒数：closeAll 自身要真的把
            //  Playwright/浏览器关掉（本机实测约 3s），那不是被启动挡住的代价。
            assertEquals("closeAll 必须能在启动完成之前返回", 1L, gateOpen.getCount());
            assertTrue("closeAll 不得挂死（实测 " + elapsedMs + "ms）", elapsedMs < 60_000L);

            gateOpen.countDown();
            try {
                abandoned.get(AWAIT_SECONDS, TimeUnit.SECONDS);
                fail("启动期间已被关停，不得返回一个可用会话");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                assertTrue("必须明确报出“启动中被关停”，实际: " + cause,
                        cause instanceof IllegalStateException
                                && cause.getMessage().contains("closed while the browser was starting"));
            }
            assertNull("被关停的会话不得留在 lastPage", harness.lastPage());

            //  关停之后必须能恢复：残留的半开资源不能把 launchLock / 会话代际卡死。
            //  用 count() 而不是 snapshot()：snapshot 会把采集异常吞成 UNSUPPORTED 快照，
            //  拿它当“会话可用”的判据是假阳性。
            BrowserCommandChannel recovered = harness.acquire(fixtureUrl());
            assertEquals("恢复后的会话必须能查询真实页面",
                    1, ((PlaywrightChannel) recovered).count(LocatorSpec.css("#open")));
            assertNotNull("恢复后的会话必须登记", harness.lastPage());
        } finally {
            gateOpen.countDown();
            pool.shutdownNow();
            harness.closeAll();
        }
    }

    @Test
    public void releaseDoesNotClosePlaywrightWhileAnotherSessionIsLaunching() throws Exception {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge 才能跑真实启动", options != null);
        int[] visits = {0};
        CountDownLatch secondLaunching = new CountDownLatch(1);
        CountDownLatch secondGateOpen = new CountDownLatch(1);
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options, () -> {
            //  只卡第二次启动：第一次要正常完成，才能构造“旧通道存在、新会话正在启动”的现场。
            if (++visits[0] >= 2) {
                secondLaunching.countDown();
                awaitQuietly(secondGateOpen);
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        BrowserCommandChannel first = null;
        try {
            first = harness.acquire(fixtureUrl());
            Future<BrowserCommandChannel> second = pool.submit(() -> harness.acquire(fixtureUrl()));
            assertTrue("第二次启动必须走到闸门",
                    secondLaunching.await(AWAIT_SECONDS, TimeUnit.SECONDS));

            //  open 此刻为空（只剩一个启动中的会话）：旧实现会顺手关掉 Playwright，
            //  正在启动的那个会话随后就会拿着死实例登记。
            //  先自证现场：启动确实处于“已开始、未登记”的中间态，否则这个用例会因为时序漂移变成空转。
            assertEquals("释放之前必须确实有一个会话在启动中", 1, harness.inFlightLaunches());
            harness.release(first);
            first = null;

            secondGateOpen.countDown();
            BrowserCommandChannel live = second.get(AWAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals("启动完成后不得残留“启动中”计数", 0, harness.inFlightLaunches());
            //  判据直接落在状态位，而不是页面往返：驱动若因环境原因断连，count() 只会抛
            //  “Playwright connection closed”，无法区分“被 release 误关”与“驱动自己死了”。
            //  页面可查性由 PlaywrightChannelPopupTest / SettleTest 在真实浏览器上覆盖。
            assertTrue("旧通道释放后，靶场不得把 Playwright 实例认领关闭",
                    harness.hasPlaywrightInstance());
            assertNotNull("新会话必须登记为当前会话", harness.lastPage());
            assertEquals("新会话必须成为当前会话",
                    ((PlaywrightChannel) live).currentPage(), harness.lastPage());
        } finally {
            secondGateOpen.countDown();
            pool.shutdownNow();
            if (first != null) {
                harness.release(first);
            }
            harness.closeAll();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(AWAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
