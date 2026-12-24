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
 * 标准 HAR 回放门面契约：框架自有 options 完整映射全部非谓词选项、不暴露 Playwright 类型，
 * 且明确不返回假句柄（Playwright 1.65 routeFromHAR 无精确注销 API）。
 */
public class RouteDslPlaybackHarTest {

    private static final Path HAR = Path.of("target/playback.har");

    @Test
    public void pageOptionsAreMappedToNativeRouteFromHar() {
        Page page = mock(Page.class);
        RouteDsl.HarPlaybackOptions options = new RouteDsl.HarPlaybackOptions(
                true, "**/api/**",
                RouteDsl.HarNotFoundAction.FALLBACK,
                RouteDsl.HarUpdateContentPolicy.EMBED,
                RouteDsl.HarUpdateMode.FULL);

        RouteDsl.playbackHar(page, HAR, options);

        ArgumentCaptor<Page.RouteFromHAROptions> captor =
                ArgumentCaptor.forClass(Page.RouteFromHAROptions.class);
        verify(page).routeFromHAR(eq(HAR), captor.capture());
        assertEquals(Boolean.TRUE, captor.getValue().update);
        assertEquals("**/api/**", captor.getValue().url);
        assertEquals(com.microsoft.playwright.options.HarNotFound.FALLBACK, captor.getValue().notFound);
        assertEquals(com.microsoft.playwright.options.RouteFromHarUpdateContentPolicy.EMBED,
                captor.getValue().updateContent);
        assertEquals(com.microsoft.playwright.options.HarMode.FULL, captor.getValue().updateMode);
        verify(page, never()).unrouteAll();
    }

    @Test
    public void contextDefaultOptionsLeaveOptionalFieldsUnset() {
        BrowserContext context = mock(BrowserContext.class);

        RouteDsl.playbackHar(context, HAR);

        ArgumentCaptor<BrowserContext.RouteFromHAROptions> captor =
                ArgumentCaptor.forClass(BrowserContext.RouteFromHAROptions.class);
        verify(context).routeFromHAR(eq(HAR), captor.capture());
        assertEquals(Boolean.FALSE, captor.getValue().update);
        assertNull("默认不下发 url 过滤", captor.getValue().url);
        assertNull("默认沿用原生 notFound", captor.getValue().notFound);
        assertNull("默认沿用原生 updateContent", captor.getValue().updateContent);
        assertNull("默认沿用原生 updateMode", captor.getValue().updateMode);
        verify(context, never()).unrouteAll();
    }

    @Test
    public void contextFullOptionsAreMappedToNativeRouteFromHar() {
        BrowserContext context = mock(BrowserContext.class);
        RouteDsl.HarPlaybackOptions options = new RouteDsl.HarPlaybackOptions(
                true, "**/orders/**",
                RouteDsl.HarNotFoundAction.ABORT,
                RouteDsl.HarUpdateContentPolicy.ATTACH,
                RouteDsl.HarUpdateMode.MINIMAL);

        RouteDsl.playbackHar(context, HAR, options);

        ArgumentCaptor<BrowserContext.RouteFromHAROptions> captor =
                ArgumentCaptor.forClass(BrowserContext.RouteFromHAROptions.class);
        verify(context).routeFromHAR(eq(HAR), captor.capture());
        assertEquals(Boolean.TRUE, captor.getValue().update);
        assertEquals("**/orders/**", captor.getValue().url);
        assertEquals(com.microsoft.playwright.options.HarNotFound.ABORT, captor.getValue().notFound);
        assertEquals(com.microsoft.playwright.options.RouteFromHarUpdateContentPolicy.ATTACH,
                captor.getValue().updateContent);
        assertEquals(com.microsoft.playwright.options.HarMode.MINIMAL, captor.getValue().updateMode);
    }

    @Test
    public void frameworkOptionsDoNotExposePlaywrightTypes() {
        for (java.lang.reflect.Method method : RouteDsl.HarPlaybackOptions.class.getDeclaredMethods()) {
            org.junit.Assert.assertFalse("门面 options 不得暴露 Playwright 原生类型："
                            + method.getName(),
                    method.getReturnType().getName().startsWith("com.microsoft.playwright"));
        }
        for (java.lang.reflect.Method method : RouteDsl.class.getDeclaredMethods()) {
            if (!method.getName().equals("playbackHar")) {
                continue;
            }
            org.junit.Assert.assertFalse("playbackHar 不得返回 Playwright 类型："
                            + method.getName(),
                    method.getReturnType().getName().startsWith("com.microsoft.playwright"));
        }
    }
}