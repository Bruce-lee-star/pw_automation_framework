package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDirection;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.lifecycle.WebSocketLifecycleImpl;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** WebSocket MONITOR：断言、方向过滤、超时、autoStop、逻辑关闭后透明透传；不使用 Mockito。 */
public class WebSocketMonitorTest {

    private FakeGuard guard;
    private BrowserContext context;

    @Before
    public void setUp() {
        guard = new FakeGuard();
        GuardedDriverCallRegistry.setInstance(guard);
        context = fakeContext();
    }

    @After
    public void tearDown() {
        WebSocketMonitorHandleRegistry.clearContext(context);
        WebSocketEvidenceRegistry.clearContext(context);
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void monitorForwardsFramesAndMatchesByDirection() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/monitor")
                .expectTextContains("pong")
                .direction(WebSocketDirection.SERVER_TO_PAGE)
                .timeoutMs(1000)
                .register();
        assertEquals(1, WebSocketMonitorHandleRegistry.sizeForTest(context));

        FakeRoute page = new FakeRoute("wss://mock/monitor", "chat");
        FakeRoute server = new FakeRoute("wss://mock/monitor", "chat");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("ping"));
        assertEquals(List.of("ping"), server.sentText);
        assertEquals(1, handle.frameCount());
        assertEquals(0, handle.matchedCount());

        server.onMessage.accept(textFrame("pong"));
        assertEquals(List.of("pong"), page.sentText);
        assertEquals(2, handle.frameCount());
        assertEquals(1, handle.matchedCount());
        assertEquals("pong", handle.awaitMatch().text());
        handle.awaitConnection();
        handle.assertNoFailures();
    }

    @Test
    public void autoStopClosesOnlyAfterMatchingFrameIsForwarded() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/auto")
                .expectTextEquals("pong")
                .direction(WebSocketDirection.SERVER_TO_PAGE)
                .autoStopOnMatch(true)
                .register();

        FakeRoute page = new FakeRoute("wss://mock/auto");
        FakeRoute server = new FakeRoute("wss://mock/auto");
        page.server = server;
        guard.open(page);

        server.onMessage.accept(textFrame("pong"));

        assertFalse(handle.isActive());
        assertEquals(0, WebSocketMonitorHandleRegistry.sizeForTest(context));
        assertEquals("命中帧必须先透传再逻辑关闭", List.of("pong"), page.sentText);
        assertEquals(1, handle.matchedCount());
    }

    @Test
    public void closedMonitorStillForwardsButStopsObserving() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/closed")
                .expectTextEquals("never")
                .register();
        FakeRoute page = new FakeRoute("wss://mock/closed");
        FakeRoute server = new FakeRoute("wss://mock/closed");
        page.server = server;
        guard.open(page);

        handle.close();
        assertFalse(handle.isActive());
        page.onMessage.accept(textFrame("after-close"));

        assertEquals("逻辑关闭后原生 handler 仍须透明转发", List.of("after-close"), server.sentText);
        assertEquals(0, handle.frameCount());
    }

    @Test
    public void awaitMatchTimesOutWhenExpectationNeverMatches() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/timeout")
                .expectTextEquals("missing")
                .timeoutMs(50)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/timeout");
        page.server = new FakeRoute("wss://mock/timeout");
        guard.open(page);

        try {
            handle.awaitMatch();
            fail("未命中时 awaitMatch 必须超时失败");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("timed out"));
            assertTrue(expected.getMessage().contains("missing"));
        }
    }

    @Test
    public void binaryFramesAreMatchedAndForwarded() {
        byte[] payload = {1, 2, 3};
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/binary")
                .expectBinaryEquals(payload)
                .direction(WebSocketDirection.PAGE_TO_SERVER)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/binary");
        FakeRoute server = new FakeRoute("wss://mock/binary");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(binaryFrame(payload));

        assertEquals(1, handle.matchedCount());
        assertNotNull(handle.awaitMatch());
        assertEquals(1, server.sentBinary.size());
        assertArrayEquals(payload, server.sentBinary.get(0));
    }

    @Test
    public void clearContextStopsObservationButKeepsForwarding() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/clear")
                .expectAnyFrame()
                .register();
        FakeRoute page = new FakeRoute("wss://mock/clear");
        FakeRoute server = new FakeRoute("wss://mock/clear");
        page.server = server;
        guard.open(page);

        assertEquals(1, WebSocketMonitorHandleRegistry.clearContext(context));
        assertFalse(handle.isActive());
        page.onMessage.accept(textFrame("late"));

        assertEquals(List.of("late"), server.sentText);
        assertEquals(0, handle.frameCount());
    }

    @Test
    public void lifecycleClearContextClosesMonitorHandle() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/lifecycle")
                .expectAnyFrame()
                .register();
        assertEquals(1, WebSocketMonitorHandleRegistry.sizeForTest(context));

        new WebSocketLifecycleImpl().clearContext(context);

        assertFalse(handle.isActive());
        assertEquals(0, WebSocketMonitorHandleRegistry.sizeForTest(context));
        try {
            WebSocketRouteDsl.on(context).monitor("wss://mock/lifecycle-late").expectAnyFrame().register();
            fail("Context 关闭清理后不得再登记新的 WebSocket 规则");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("closing or closed"));
        }
    }

    @Test
    public void connectionCloseIsForwardedAndCounted() {
        WebSocketMonitorHandle handle = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/close")
                .expectAnyFrame()
                .register();
        FakeRoute page = new FakeRoute("wss://mock/close");
        FakeRoute server = new FakeRoute("wss://mock/close");
        page.server = server;
        guard.open(page);

        server.dispatchClose(1000, "bye");

        assertEquals(1, handle.closedConnectionCount());
        assertEquals("服务端关闭应转发到页面端", 1, page.closeCalls);
        handle.assertNoFailures();
    }

    @Test
    public void invalidMonitorConfigurationFailsFast() {
        try {
            WebSocketRouteDsl.on(context).monitor("wss://mock/invalid").timeoutMs(-1);
            fail("negative timeoutMs must fail fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("timeoutMs"));
        }
        try {
            WebSocketRouteDsl.on(context).monitor("wss://mock/invalid").minMatches(0);
            fail("minMatches < 1 must fail fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("minMatches"));
        }
    }

    private static BrowserContext fakeContext() {
        return (BrowserContext) Proxy.newProxyInstance(
                BrowserContext.class.getClassLoader(),
                new Class<?>[] {BrowserContext.class},
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) {
                        return "fake-browser-context";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }

    private static WebSocketFrame textFrame(String text) {
        return new WebSocketFrame() {
            @Override
            public byte[] binary() {
                return null;
            }

            @Override
            public String text() {
                return text;
            }
        };
    }

    private static WebSocketFrame binaryFrame(byte[] bytes) {
        byte[] copy = bytes.clone();
        return new WebSocketFrame() {
            @Override
            public byte[] binary() {
                return copy.clone();
            }

            @Override
            public String text() {
                return null;
            }
        };
    }

    private static final class FakeGuard implements GuardedDriverCall {

        private Consumer<Object> handler;

        @Override
        public <T> T guarded(String opName, long boundMs, OnTimeout policy, Callable<T> action) {
            try {
                return action.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void routeWebSocket(Object target, String urlGlob, Consumer<Object> routeHandler) {
            this.handler = routeHandler;
        }

        @Override
        public void routeWebSocket(Object target, Pattern urlPattern, Consumer<Object> routeHandler) {
            this.handler = routeHandler;
        }

        void open(WebSocketRoute route) {
            assertNotNull("DSL 必须先注册 routeWebSocket handler", handler);
            handler.accept(route);
        }
    }

    private static final class FakeRoute implements WebSocketRoute {

        private final String url;
        private final List<String> protocols;
        private final List<String> sentText = new CopyOnWriteArrayList<>();
        private final List<byte[]> sentBinary = new CopyOnWriteArrayList<>();
        private FakeRoute server;
        private Consumer<WebSocketFrame> onMessage;
        private BiConsumer<Integer, String> onClose;
        private int closeCalls;

        private FakeRoute(String url, String... protocols) {
            this.url = url;
            this.protocols = List.of(protocols);
        }

        @Override
        public void close(CloseOptions options) {
            closeCalls++;
        }

        void dispatchClose(int code, String reason) {
            if (onClose != null) {
                onClose.accept(code, reason);
            }
        }

        @Override
        public WebSocketRoute connectToServer() {
            return server;
        }

        @Override
        public void onClose(BiConsumer<Integer, String> handler) {
            this.onClose = handler;
        }

        @Override
        public void onMessage(Consumer<WebSocketFrame> handler) {
            this.onMessage = handler;
        }

        @Override
        public void send(String message) {
            sentText.add(message);
        }

        @Override
        public void send(byte[] message) {
            sentBinary.add(message.clone());
        }

        @Override
        public String url() {
            return url;
        }

        @Override
        public List<String> protocols() {
            return protocols;
        }
    }
}