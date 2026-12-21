package com.hsbc.cmb.hk.dbb.automation.framework.core.time;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.ManualClock;
import org.junit.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link FrameworkClock} 的安装/恢复契约。
 *
 * <p>之所以把这几个断言看得重要：Surefire 默认 {@code reuseForks=true}，虚拟时间一旦泄漏到后续用例，
 * 表现会是"别处的超时突然永不成立"，排查成本极高。</p>
 */
public class FrameworkClockTest {

    @Test
    public void defaultsToSystemTime() {
        assertTrue("默认必须是真实时间（测试安装后未恢复会在这里暴露）", FrameworkClock.isSystemTime());
    }

    @Test
    public void processStartIsFixedAndPrecedesCurrentTime() {
        long first = FrameworkClock.processStartTimeMillis();
        long second = FrameworkClock.processStartTimeMillis();

        assertEquals(first, second);
        assertTrue(first > 0L);
        assertTrue(first <= FrameworkClock.currentTimeMillis());
    }

    @Test
    public void installedVirtualTimeDrivesReadsAndIsRestoredOnClose() throws Exception {
        long before = FrameworkClock.currentTimeMillis();
        assertTrue(before > 0L);

        ManualClock clock = new ManualClock(1_000L);
        try (AutoCloseable ignored = clock.install()) {
            assertFalse(FrameworkClock.isSystemTime());
            assertEquals(1_000L, FrameworkClock.currentTimeMillis());
            assertEquals(0L, FrameworkClock.nanoTime());

            clock.advanceMillis(120L);

            assertEquals(1_120L, FrameworkClock.currentTimeMillis());
            assertEquals(120L * 1_000_000L, FrameworkClock.nanoTime());
            assertEquals(Instant.ofEpochMilli(1_120L), FrameworkClock.instant());
            assertEquals(LocalDateTime.ofInstant(Instant.ofEpochMilli(1_120L), ZoneId.systemDefault()),
                    FrameworkClock.localDateTime());
        }

        assertTrue("关闭句柄必须恢复到真实时间", FrameworkClock.isSystemTime());
    }

    @Test
    public void nestedInstallRestoresPreviousLayerOnly() throws Exception {
        ManualClock outer = new ManualClock(500L);
        try (AutoCloseable outerHandle = outer.install()) {
            ManualClock inner = new ManualClock(9_000L);
            try (AutoCloseable innerHandle = inner.install()) {
                assertEquals(9_000L, FrameworkClock.currentTimeMillis());
            }
            assertEquals("内层关闭后应回到外层虚拟时间", 500L, FrameworkClock.currentTimeMillis());
            assertFalse(FrameworkClock.isSystemTime());
        }
        assertTrue(FrameworkClock.isSystemTime());
    }
}
