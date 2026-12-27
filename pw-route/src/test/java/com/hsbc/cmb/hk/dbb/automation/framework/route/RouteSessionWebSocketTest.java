package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteSession;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketAction;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockOptions;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockReply;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** RouteSession 统一收集 WebSocket 句柄、RouteDsl 统一清理与 WebSocket 失败可观测性。 */
public class RouteSessionWebSocketTest {

    private final GuardedDriverCall guard = mock(GuardedDriverCall.class);
    private BrowserContext context;

    @Before
    public void setUp() {
        GuardedDriverCallRegistry.setInstance(guard);
        context = mock(BrowserContext.class);
    }

    @After
    public void tearDown() {
        if (context != null) {
            WebSocketMockHandleRegistry.clearContext(context);
        }
        WebSocketMockHandleRegistry.clearAll();
        RouteDsl.resetAll();
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void sessionCollectsAndClosesWebSocketHandle() {
        RouteSession session = RouteDsl.session(context);
        WebSocketMockHandle handle = session.websocket()
                .mock("wss://mock/session", WebSocketMockOptions.DEFAULT);

        assertTrue(handle.isActive());
        assertEquals(1, WebSocketMockHandleRegistry.sizeForTest(context));

        session.close();

        assertFalse("RouteSession.close 必须关闭 WebSocket 句柄", handle.isActive());
        assertEquals(0, WebSocketMockHandleRegistry.sizeForTest(context));
    }

    @Test
    public void clearRulesClosesHttpAndWebSocketHandles() {
        WebSocketMockHandle handle = RouteDsl.on(context)
                .websocket().mock("wss://mock/clear", WebSocketMockOptions.DEFAULT);

        int cleared = RouteDsl.clearRules(context);

        assertEquals("无 HTTP runtime 时仍应统计已关闭的 WebSocket 句柄", 1, cleared);
        assertFalse(handle.isActive());
        assertEquals(0, WebSocketMockHandleRegistry.sizeForTest(context));
    }

    @Test
    public void clearRulesAllClosesAllWebSocketHandles() {
        BrowserContext second = mock(BrowserContext.class);
        try {
            WebSocketMockHandle firstHandle = WebSocketRouteDsl.on(context)
                    .mock("wss://mock/one", WebSocketMockOptions.DEFAULT);
            WebSocketMockHandle secondHandle = WebSocketRouteDsl.on(second)
                    .mock("wss://mock/two", WebSocketMockOptions.DEFAULT);

            RouteDsl.clearRulesAll();

            assertFalse(firstHandle.isActive());
            assertFalse(secondHandle.isActive());
            assertEquals(0, WebSocketMockHandleRegistry.sizeForTest(context));
            assertEquals(0, WebSocketMockHandleRegistry.sizeForTest(second));
        } finally {
            WebSocketMockHandleRegistry.clearContext(second);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void failureObservabilityTracksSanitizedDetailsAndAssertNoFailuresThrows() {
        WebSocketRoute route = mock(WebSocketRoute.class);
        when(route.url()).thenReturn("wss://mock/fail?token=secretUrl");
        when(route.protocols()).thenReturn(List.of());
        WebSocketMockHandle handle = WebSocketRouteDsl.on(context).mock(
                "wss://mock/fail**",
                frame -> WebSocketMockReply.of(WebSocketAction.sendTextToServer("to-server")));

        ArgumentCaptor<Consumer<Object>> routeCaptor = ArgumentCaptor.forClass(Consumer.class);
        verify(guard).routeWebSocket(eq(context), any(Pattern.class), routeCaptor.capture());
        routeCaptor.getValue().accept(route);

        ArgumentCaptor<Consumer<WebSocketFrame>> frameCaptor = ArgumentCaptor.forClass(Consumer.class);
        verify(route).onMessage(frameCaptor.capture());
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("hello");
        frameCaptor.getValue().accept(frame);

        assertEquals(1, handle.failureCount());
        assertFalse("失败摘要不得泄漏 URL 敏感参数", handle.failures().get(0).contains("secretUrl"));
        try {
            handle.assertNoFailures();
            fail("存在 fail-open 时 assertNoFailures 必须失败");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("WebSocket mock failed open 1 time(s)"));
        }

        handle.close();
        assertEquals("close 后仍应保留失败计数供断言", 1, handle.failureCount());
    }
}