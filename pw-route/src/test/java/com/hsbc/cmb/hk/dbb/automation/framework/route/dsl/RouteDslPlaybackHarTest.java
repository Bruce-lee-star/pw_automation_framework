package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 标准 HAR 回放门面契约：框架自有 options 映射、close 不误清规则。
 *
 * <p>关键回归点：句柄 close() 绝不调用 {@code unrouteAll()} —— 那会清掉框架注册的 HTTP 规则，
 * HAR 回放规则只能由 context/page 生命周期统一回收。
 */
public class RouteDslPlaybackHarTest {

    private static final Path HAR = Path.of("target/playback.har");

    @Test
    public void pageOptionsAreMappedToNativeRouteFromHarAndCloseKeepsRules() throws Exception {
        Page page = mock(Page.class);
        RouteDsl.HarPlaybackOptions options = new RouteDsl.HarPlaybackOptions(true, "**/api/**");

        AutoCloseable handle = RouteDsl.playbackHar(page, HAR, options);

        ArgumentCaptor<Page.RouteFromHAROptions> captor =
                ArgumentCaptor.forClass(Page.RouteFromHAROptions.class);
        verify(page).routeFromHAR(eq(HAR), captor.capture());
        assertEquals(Boolean.TRUE, captor.getValue().update);
        assertEquals("**/api/**", captor.getValue().url);

        handle.close();
        handle.close();   // 幂等
        verify(page, never()).unrouteAll();
    }

    @Test
    public void contextDefaultOptionsAreMappedAndCloseKeepsRules() throws Exception {
        BrowserContext context = mock(BrowserContext.class);

        AutoCloseable handle = RouteDsl.playbackHar(context, HAR);

        ArgumentCaptor<BrowserContext.RouteFromHAROptions> captor =
                ArgumentCaptor.forClass(BrowserContext.RouteFromHAROptions.class);
        verify(context).routeFromHAR(eq(HAR), captor.capture());
        assertEquals(Boolean.FALSE, captor.getValue().update);
        assertNull("默认不下发 url 过滤", captor.getValue().url);

        handle.close();
        verify(context, never()).unrouteAll();
    }

    @Test
    public void frameworkOptionsDoNotExposePlaywrightTypes() {
        for (java.lang.reflect.Method method : RouteDsl.HarPlaybackOptions.class.getDeclaredMethods()) {
            org.junit.Assert.assertFalse("门面 options 不得暴露 Playwright 原生类型："
                            + method.getName(),
                    method.getReturnType().getName().startsWith("com.microsoft.playwright"));
        }
    }
}
