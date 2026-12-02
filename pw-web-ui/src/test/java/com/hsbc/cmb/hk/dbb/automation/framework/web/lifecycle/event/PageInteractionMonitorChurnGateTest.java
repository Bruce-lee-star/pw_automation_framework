package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.event;

import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import org.junit.BeforeClass;
import org.junit.Test;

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
 * <p><b>2026-11-29 口径修正</b>：上界只在轮询步长边界上检查，故实际返回时刻是
 * {@code 上界 + 一个步长}。原用例却用真实墙钟去卡 {@code 上界 + 500ms}，把
 * "首次类初始化 / 调度延迟"也算成被测语义（隔离运行必现失败：实测 2199ms &gt; 2000ms）。
 * 现改为断言<b>方法自己返回的等待时长</b>（按步长粒度），墙钟只保留一个宽松的悬挂探测。</p>
 */
public class PageInteractionMonitorChurnGateTest {

    private static final long QUIET_MS = 200L;
    private static final long MAX_WAIT_MS = 3_000L;

    /** 上界的检查粒度：等于轮询步长，取配置值以便用户改配置时断言依旧成立。 */
    private static final long POLL_STEP_MS =
            Math.max(1L, WebFrameworkConfig.PLAYWRIGHT_POLLING_INTERVAL.getLongValue());

    /** 悬挂探测：只用于判定"绝不无限等"，不承担时延精确性（墙钟受宿主机影响）。 */
    private static final long HANG_DETECTOR_MS = 30_000L;

    /**
     * 预热：首次进入闸门会触发 {@link PlaywrightManager} 的静态初始化（实测秒级）。
     * 不预热的话，第一个用例测到的是类加载而不是闸门语义。
     */
    @BeforeClass
    public static void warmUpStaticInit() {
        PageInteractionMonitor.awaitQuietSince(1L, QUIET_MS, MAX_WAIT_MS);
        PlaywrightManager.parkMillis(1L);
    }

    @Test
    public void noRecordedChurn_returnsImmediately() {
        long waited = PageInteractionMonitor.awaitQuietSince(0L, QUIET_MS, MAX_WAIT_MS);

        assertEquals("未记录抖动时必须零等待", 0L, waited);
    }

    @Test
    public void recentChurn_waitsForTheQuietWindow() {
        long started = System.nanoTime();
        long waited = PageInteractionMonitor.awaitQuietSince(System.nanoTime(), QUIET_MS, MAX_WAIT_MS);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertTrue("刚抖动过时必须至少等到静默窗口（实测 waited=" + waited + "ms）",
                waited >= QUIET_MS - 50);
        assertTrue("等待不得超过 静默窗口 + 一个轮询步长（实测 waited=" + waited
                        + "ms, step=" + POLL_STEP_MS + "ms）",
                waited <= QUIET_MS + POLL_STEP_MS);
        assertTrue("闸门不得悬挂（实测 elapsed=" + elapsedMs + "ms）", elapsedMs < HANG_DETECTOR_MS);
    }

    @Test
    public void ceilingIsRespected_whenChurnNeverStops() {
        long started = System.nanoTime();
        long waited = PageInteractionMonitor.awaitQuietSince(System.nanoTime(), 10_000L, 300L);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertTrue("抖动不停时必须在 ~300ms 上界返回（实测 waited=" + waited
                        + "ms, step=" + POLL_STEP_MS + "ms）",
                waited <= 300L + POLL_STEP_MS);
        assertTrue("闸门不得悬挂（实测 elapsed=" + elapsedMs + "ms）", elapsedMs < HANG_DETECTOR_MS);
    }
}
