package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandler;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockOptions;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteHandle;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * WebSocket 句柄统一契约与关闭语义：统一接口、close 幂等、关闭后透传/清理/重新注册；
 * 不使用 Mockito。
 */
public class WebSocketHandleLifecycleTest {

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
        WebSocketRouteDsl.clearRules(context);
        WebSocketEvidenceRegistry.clearContext(context);
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void allHandlesImplementUnifiedContractAndCloseIdempotently() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/contract-monitor")
                .expectAnyFrame()
                .register();
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/contract-modify")
                .pageToServer()
                    .whenAny()
                    .forward()
                .register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/contract-delay")
                .pageToServer()
                    .whenAny()
                    .delayMs(0)
                .register();
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/contract-mock", WebSocketMockOptions.DEFAULT);

        List<WebSocketRouteHandle> handles = List.of(monitor, modify, delay, mock);
        for (WebSocketRouteHandle handle : handles) {
            assertTrue(handle.isActive());
            handle.close();
            handle.close();
            assertFalse(handle.isActive());
            assertEquals(0, handle.failureCount());
            assertTrue(handle.failures().isEmpty());
            handle.assertNoFailures();
        }
    }

    @Test
    public void monitorCloseWakesAwaitAndDoesNotRecordFailure() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/await-close")
                .expectTextEquals("never")
                .timeoutMs(5000)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/await-close");
        page.server = new FakeRoute("wss://mock/await-close");
        guard.open(page);

        monitor.close();
        monitor.close();
        try {
            monitor.awaitMatch();
            fail("关闭后的 MONITOR awaitMatch 必须立即返回已关闭错误");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("closed"));
        }
        monitor.assertNoFailures();
    }

    @Test
    public void modifyCloseStopsRewritingAndRestoresPassThrough() {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/modify-close")
                .pageToServer()
                    .whenTextContains("ping")
                    .replaceText("pong")
                .register();
        FakeRoute page = new FakeRoute("wss://mock/modify-close");
        FakeRoute server = new FakeRoute("wss://mock/modify-close");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("ping-1"));
        modify.close();
        modify.close();
        page.onMessage.accept(textFrame("ping-2"));

        assertEquals(List.of("pong", "ping-2"), server.sentText);
        assertEquals(1, modify.modifiedCount());
        modify.assertNoFailures();
    }

    @Test
    public void delayCloseCancelsPendingAndForwardsImmediately() {
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/delay-close")
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(300)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/delay-close");
        FakeRoute server = new FakeRoute("wss://mock/delay-close");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow-1"));
        assertEquals(1, delay.pendingDelayedFrames());
        delay.close();
        delay.close();
        page.onMessage.accept(textFrame("after-close"));

        assertEquals(0, delay.pendingDelayedFrames());
        assertEquals(List.of("after-close"), server.sentText);
        delay.assertNoFailures();
    }

    @Test
    public void mockCloseFallsBackToTransparentPassThroughForNewConnections() {
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/mock-new-connection", WebSocketMockOptions.DEFAULT);
        mock.close();
        mock.close();

        FakeRoute page = new FakeRoute("wss://mock/mock-new-connection");
        FakeRoute server = new FakeRoute("wss://mock/mock-new-connection");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("from-page"));
        server.onMessage.accept(textFrame("from-server"));

        assertEquals(List.of("from-page"), server.sentText);
        assertEquals(List.of("from-server"), page.sentText);
        mock.assertNoFailures();
    }

    @Test
    public void mockCloseForwardsExistingHandlerConnectionWhenServerConnected() {
        WebSocketMockHandler handler = frame -> null;
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/mock-existing-connection", handler,
                        WebSocketMockOptions.builder().connectToServer(true).build());
        FakeRoute page = new FakeRoute("wss://mock/mock-existing-connection");
        FakeRoute server = new FakeRoute("wss://mock/mock-existing-connection");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("before-close"));
        mock.close();
        mock.close();
        page.onMessage.accept(textFrame("after-close"));
        server.onMessage.accept(textFrame("server-after-close"));

        assertEquals(List.of("before-close", "after-close"), server.sentText);
        assertEquals(List.of("server-after-close"), page.sentText);
        assertNotNull(page.onClose);
        page.onClose.accept(1000, "bye");
        assertEquals(1, server.closes.size());
        mock.assertNoFailures();
    }

    @Test
    public void clearRulesClosesOnlyWebSocketHandlesAndAllowsReregistration() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/clear-monitor").expectAnyFrame().register();
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/clear-modify")
                .pageToServer().whenAny().drop().register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/clear-delay")
                .pageToServer().whenAny().delayMs(0).register();
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/clear-mock", WebSocketMockOptions.DEFAULT);

        int closed = RouteDsl.on(context).websocket().clearRules();
        assertEquals(4, closed);
        for (WebSocketRouteHandle handle : List.of(monitor, modify, delay, mock)) {
            assertFalse(handle.isActive());
        }
        assertEquals(0, WebSocketRouteDsl.clearRules(context));

        WebSocketMonitorHandle reRegistered = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/clear-again").expectAnyFrame().register();
        assertNotNull(reRegistered);
        assertTrue(reRegistered.isActive());
        reRegistered.close();
    }

    @Test
    public void routeDslWebSocketGlobScopeChainsAllCapabilities() {
        WebSocketRouteHandle monitor = RouteDsl.on(context)
                .websocket("wss://mock/scope-monitor")
                .monitor().expectAnyFrame().register();
        WebSocketRouteHandle modify = RouteDsl.on(context)
                .websocket("wss://mock/scope-modify")
                .modify().pageToServer().whenAny().forward().register();
        WebSocketRouteHandle delay = RouteDsl.on(context)
                .websocket("wss://mock/scope-delay")
                .delay().pageToServer().whenAny().delayMs(0).register();
        WebSocketRouteHandle mock = RouteDsl.on(context)
                .websocket("wss://mock/scope-mock")
                .mock(WebSocketMockOptions.DEFAULT);

        for (WebSocketRouteHandle handle : List.of(monitor, modify, delay, mock)) {
            assertTrue(handle.isActive());
            handle.close();
            assertFalse(handle.isActive());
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
        private final List<String> closes = new CopyOnWriteArrayList<>();
        private FakeRoute server;
        private Consumer<WebSocketFrame> onMessage;
        private BiConsumer<Integer, String> onClose;

        private FakeRoute(String url, String... protocols) {
            this.url = url;
            this.protocols = List.of(protocols);
        }

        @Override
        public void close(CloseOptions options) {
            closes.add(String.valueOf(options == null ? null : options.reason));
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