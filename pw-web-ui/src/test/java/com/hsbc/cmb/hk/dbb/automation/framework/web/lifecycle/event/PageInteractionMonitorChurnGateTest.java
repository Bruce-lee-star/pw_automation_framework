package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.ManualClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 抖动闸门契约测试（{@link PageInteractionMonitor#awaitQuietSince(long, long, long)}）。
 *
 * <p>钉住三件事，防止"闸门"退化成"盲等"或"无限等"：</p>
 * <ol>
 *   <li>无抖动记录时<b>零等待</b>（正常路径不能被拖慢）；</li>
 *   <li>刚抖动过时<b>至少等满一个静默窗口</b>（否则闸门形同虚设）；</li>
 *   <li>抖动不停时<b>有硬上界</b>（绝不无限等 —— 上界到点即放行，由元素操作自身
 *       actionability 等待 + 导航丢失重试兜底）。</li>
 * </ol>
 *
 * <p>等待语义由 {@link FrameworkClock} 的虚拟时间和注入的 park 步骤驱动：用例不睡真实墙钟，
 * 宿主机调度延迟因此不再进入断言；生产路径仍绑定 {@code PlaywrightManager.parkMillis}。</p>
 */
public class PageInteractionMonitorChurnGateTest {

    private static final long QUIET_MS = 200L;
    private static final long MAX_WAIT_MS = 3_000L;

    /** 上界的检查粒度：等于轮询步长，取配置值以便用户改配置时断言依旧成立。 */
    private static final long POLL_STEP_MS =
            Math.max(1L, WebFrameworkConfig.PLAYWRIGHT_POLLING_INTERVAL.getLongValue());

    @Test
    public void noRecordedChurn_returnsImmediately() {
        long waited = PageInteractionMonitor.awaitQuietSince(0L, QUIET_MS, MAX_WAIT_MS);

        assertEquals("未记录抖动时必须零等待", 0L, waited);
    }

    @Test
    public void recentChurn_waitsForTheQuietWindow() throws Exception {
        ManualClock clock = new ManualClock(1_000L);
        try (AutoCloseable ignored = clock.install()) {
            clock.advanceMillis(1L);
            AtomicInteger parks = new AtomicInteger();
            long waited = PageInteractionMonitor.awaitQuietSince(
                    FrameworkClock.nanoTime(), QUIET_MS, MAX_WAIT_MS,
                    stepMs -> {
                        parks.incrementAndGet();
                        clock.advanceMillis(stepMs);
                    });

            assertTrue("刚抖动过时必须至少等到静默窗口（实测 waited=" + waited + "ms）",
                    waited >= QUIET_MS);
            assertTrue("等待不得超过 静默窗口 + 一个轮询步长（实测 waited=" + waited
                            + "ms, step=" + POLL_STEP_MS + "ms）",
                    waited <= QUIET_MS + POLL_STEP_MS);
            assertEquals("应按步长推进到静默窗口",
                    (QUIET_MS + POLL_STEP_MS - 1L) / POLL_STEP_MS, (long) parks.get());
        }
    }

    @Test
    public void ceilingIsRespected_whenChurnNeverStops() throws Exception {
        ManualClock clock = new ManualClock(1_000L);
        try (AutoCloseable ignored = clock.install()) {
            clock.advanceMillis(1L);
            AtomicInteger parks = new AtomicInteger();
            long waited = PageInteractionMonitor.awaitQuietSince(
                    FrameworkClock.nanoTime(), 10_000L, 300L,
                    stepMs -> {
                        parks.incrementAndGet();
                        clock.advanceMillis(stepMs);
                    });

            assertTrue("抖动不停时必须在 ~300ms 上界返回（实测 waited=" + waited
                            + "ms, step=" + POLL_STEP_MS + "ms）",
                    waited >= 300L && waited <= 300L + POLL_STEP_MS);
            assertEquals("上界必须在一个步长内命中，不得继续 park",
                    (300L + POLL_STEP_MS - 1L) / POLL_STEP_MS, (long) parks.get());
        }
    }
}
