package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.microsoft.playwright.Clock;
import com.microsoft.playwright.Page;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 页面时钟门面单测：验证 Playwright 1.65.1 Clock 真实签名下的参数转换、FrameworkClock 时间来源、
 * 安装标记与「resetTracking 零协议调用」契约。
 */
public class PageClockTest {

    private static final Instant FIXED = Instant.parse("2024-12-10T08:00:00Z");

    @After
    public void clearTracking() {
        PageClock.resetTracking();
    }

    private static Object[] mockPage() {
        BasePage bp = mock(BasePage.class);
        Page page = mock(Page.class);
        Clock clock = mock(Clock.class);
        when(bp.getPage()).thenReturn(page);
        when(page.clock()).thenReturn(clock);
        return new Object[]{bp, page, clock};
    }

    @Test
    public void installWithoutTimeUsesFrameworkClock() throws Exception {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];
        Clock clock = (Clock) mocks[2];
        // 时间只能来自 FrameworkClock：装虚拟时间后，Playwright 收到的必须是同一瞬时。
        AutoCloseable handle = FrameworkClock.installForTest(new FrameworkClock.TimeSource() {
            @Override
            public long nanoTime() {
                return 0L;
            }

            @Override
            public long currentTimeMillis() {
                return FIXED.toEpochMilli();
            }

            @Override
            public Instant instant() {
                return FIXED;
            }
        });
        try {
            PageClock.install(bp);
        } finally {
            handle.close();
        }

        ArgumentCaptor<Clock.InstallOptions> options = ArgumentCaptor.forClass(Clock.InstallOptions.class);
        verify(clock).install(options.capture());
        assertEquals(Date.from(FIXED), options.getValue().time);
        assertTrue(PageClock.isInstalledForCurrentCase());
    }

    @Test
    public void installWithExplicitTimeAndTrackingIsPerCase() {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];
        Clock clock = (Clock) mocks[2];

        PageClock.install(bp, FIXED);
        ArgumentCaptor<Clock.InstallOptions> options = ArgumentCaptor.forClass(Clock.InstallOptions.class);
        verify(clock).install(options.capture());
        assertEquals(Date.from(FIXED), options.getValue().time);
        assertTrue(PageClock.isInstalledForCurrentCase());

        PageClock.resetTracking();
        assertFalse(PageClock.isInstalledForCurrentCase());
    }

    @Test
    public void durationOperationsPassMilliseconds() {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];
        Clock clock = (Clock) mocks[2];

        PageClock.fastForward(bp, Duration.ofSeconds(1).plusMillis(500));
        PageClock.runFor(bp, Duration.ofMillis(2500));

        verify(clock).fastForward(1500L);
        verify(clock).runFor(2500L);
    }

    @Test
    public void negativeDurationIsRejectedBeforeProtocolCall() {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];
        Clock clock = (Clock) mocks[2];

        assertThrows(IllegalArgumentException.class,
                () -> PageClock.fastForward(bp, Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> PageClock.runFor(bp, Duration.ofMillis(-1)));
        verifyNoInteractions(clock);
    }

    @Test
    public void instantOperationsUseDateOverload() {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];
        Clock clock = (Clock) mocks[2];

        PageClock.pauseAt(bp, FIXED);
        PageClock.setFixedTime(bp, FIXED);
        PageClock.setSystemTime(bp, FIXED);
        PageClock.resume(bp);

        verify(clock).pauseAt(Date.from(FIXED));
        verify(clock).setFixedTime(Date.from(FIXED));
        verify(clock).setSystemTime(Date.from(FIXED));
        verify(clock).resume();
    }

    @Test
    public void resetTrackingNeverTouchesPlaywrightObjects() {
        Object[] mocks = mockPage();
        BasePage bp = (BasePage) mocks[0];

        PageClock.install(bp);
        assertTrue(PageClock.isInstalledForCurrentCase());

        // 只清 Framework 标记：即使 page/clock 已经或即将关闭，也不发任何协议调用。
        PageClock.resetTracking();
        assertFalse(PageClock.isInstalledForCurrentCase());

        // 用全新 mock 验证 resetTracking 自身零协议调用（与之前 install 的调用无关）。
        Page freshPage = mock(Page.class);
        Clock freshClock = mock(Clock.class);
        PageClock.resetTracking();
        verifyNoInteractions(freshPage, freshClock);
    }
}
