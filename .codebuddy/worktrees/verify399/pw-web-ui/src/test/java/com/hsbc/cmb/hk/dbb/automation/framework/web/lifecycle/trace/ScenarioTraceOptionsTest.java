package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Tracing;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 1.63 trace 新快照选项的接线测试（mock，无浏览器）。 */
public class ScenarioTraceOptionsTest {

    private static final String TRACE_ENABLED = "playwright.context.trace.enabled";
    private static final String ARIA = "playwright.context.trace.aria.snapshots";
    private static final String SCREEN = "playwright.context.trace.screen.snapshots";

    @Test
    public void onContextCreated_passesAriaAndScreenSnapshotOptions() {
        System.setProperty(TRACE_ENABLED, "true");
        System.setProperty(ARIA, "true");
        System.setProperty(SCREEN, "true");
        FrameworkConfigManager.clearCache();

        BrowserContext context = mock(BrowserContext.class);
        Tracing tracing = mock(Tracing.class);
        when(context.tracing()).thenReturn(tracing);

        try {
            ScenarioTraceRecorder.onContextCreated(context);

            ArgumentCaptor<Tracing.StartOptions> captor = ArgumentCaptor.forClass(Tracing.StartOptions.class);
            verify(tracing).start(captor.capture());
            assertEquals("ARIA 快照开关必须透传给 Playwright", Boolean.TRUE, captor.getValue().ariaSnapshots);
            assertEquals("整页快照开关必须透传给 Playwright", Boolean.TRUE, captor.getValue().screenSnapshots);
        } finally {
            System.clearProperty(TRACE_ENABLED);
            System.clearProperty(ARIA);
            System.clearProperty(SCREEN);
            FrameworkConfigManager.clearCache();
        }
    }
}
