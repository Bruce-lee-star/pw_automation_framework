package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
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
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** WebSocket DELAY：延迟转发、未命中透传、队列上限 fail-open、关闭取消、连接关闭取消；不使用 Mockito。 */
public class WebSocketDelayTest {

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
        WebSocketDelayHandleRegistry.clearContext(context);
        WebSocketEvidenceRegistry.clearContext(context);
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void matchingFrameIsDelayedAndOtherFrameIsForwardedImmediately() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/delay")
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(80)
                .register();
        assertEquals(1, WebSocketDelayHandleRegistry.sizeForTest(context));
        FakeRoute page = new FakeRoute("wss://mock/delay");
        FakeRoute server = new FakeRoute("wss://mock/delay");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow-1"));
        page.onMessage.accept(textFrame("fast"));

        assertEquals("未命中帧必须立即透传", List.of("fast"), server.sentText);
        assertEquals(1, handle.pendingDelayedFrames());
        assertEquals(1, handle.delayedCount());

        awaitTrue(() -> server.sentText.contains("slow-1"), 1500);
        assertTrue(server.sentText.contains("slow-1"));
        assertEquals(0, handle.pendingDelayedFrames());
        handle.assertNoFailures();
    }

    @Test
    public void serverToPageDelayAndZeroDelayForwardImmediately() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay(Pattern.compile("wss://mock/delay/.*"))
                .serverToPage()
                    .whenTextEquals("slow")
                    .delayMs(60)
                .serverToPage()
                    .whenTextEquals("instant")
                    .delayMs(0)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/delay/1");
        FakeRoute server = new FakeRoute("wss://mock/delay/1");
        page.server = server;
        guard.open(page);

        server.onMessage.accept(textFrame("slow"));
        assertEquals(List.of(), page.sentText);
        awaitTrue(() -> page.sentText.contains("slow"), 1500);

        server.onMessage.accept(textFrame("instant"));
        assertEquals(List.of("slow", "instant"), page.sentText);
        assertEquals(1, handle.delayedCount());
    }

    @Test
    public void closeCancelsPendingDelayedFrames() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/close")
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(300)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/close");
        FakeRoute server = new FakeRoute("wss://mock/close");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow"));
        assertEquals(1, handle.pendingDelayedFrames());
        handle.close();

        assertFalse(handle.isActive());
        assertEquals(0, handle.pendingDelayedFrames());
        assertEquals(0, WebSocketDelayHandleRegistry.sizeForTest(context));
        Thread.sleep(450);
        assertEquals("逻辑关闭必须取消待发送帧", List.of(), server.sentText);
    }

    @Test
    public void connectionCloseCancelsPendingDelayedFrames() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/conn-close")
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(300)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/conn-close");
        FakeRoute server = new FakeRoute("wss://mock/conn-close");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow"));
        assertEquals(1, handle.pendingDelayedFrames());
        assertNotNull("MONITOR/MODIFY/DELAY 基类必须注册 onClose 以取消延迟帧", page.onClose);
        page.onClose.accept(1000, "bye");

        assertEquals(0, handle.pendingDelayedFrames());
        Thread.sleep(450);
        assertEquals("连接关闭必须取消待发送帧", List.of(), server.sentText);
        assertEquals(1, server.closes.size());
    }

    @Test
    public void pendingOverflowFailsOpenAndForwardsImmediately() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/overflow")
                .maxPendingFrames(1)
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(250)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/overflow");
        FakeRoute server = new FakeRoute("wss://mock/overflow");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow-1"));
        page.onMessage.accept(textFrame("slow-2"));

        assertEquals("队列超限帧必须 fail-open 立即透传", List.of("slow-2"), server.sentText);
        assertEquals(1, handle.failureCount());
        assertEquals(1, handle.pendingDelayedFrames());
        awaitTrue(() -> server.sentText.contains("slow-1"), 1500);
        assertEquals(0, handle.pendingDelayedFrames());
    }

    @Test
    public void closedHandleForwardsWithoutDelay() {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/closed")
                .pageToServer()
                    .whenTextContains("slow")
                    .delayMs(300)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/closed");
        FakeRoute server = new FakeRoute("wss://mock/closed");
        page.server = server;
        guard.open(page);

        handle.close();
        page.onMessage.accept(textFrame("slow"));

        assertEquals(List.of("slow"), server.sentText);
        assertEquals(0, handle.pendingDelayedFrames());
    }

    @Test
    public void invalidDelayConfigurationFailsFast() {
        try {
            WebSocketRouteDsl.on(context).delay("wss://mock/invalid").pageToServer().delayMs(-1);
            fail("负延迟必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("delayMs"));
        }
        try {
            WebSocketRouteDsl.on(context).delay("wss://mock/invalid").maxPendingFrames(0);
            fail("maxPendingFrames < 1 必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxPendingFrames"));
        }
        try {
            WebSocketRouteDsl.on(context).delay("wss://mock/invalid").register();
            fail("无规则 DELAY 必须 fail-fast");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("at least one rule"));
        }
    }

    @Test
    public void lifecycleClearContextCancelsPendingAndRejectsLateRegistration() throws Exception {
        WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
                .delay("wss://mock/lifecycle")
                .pageToServer()
                    .whenAny()
                    .delayMs(300)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/lifecycle");
        FakeRoute server = new FakeRoute("wss://mock/lifecycle");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("slow"));
        assertEquals(1, handle.pendingDelayedFrames());
        new WebSocketLifecycleImpl().clearContext(context);

        assertFalse(handle.isActive());
        assertEquals(0, handle.pendingDelayedFrames());
        assertEquals(0, WebSocketDelayHandleRegistry.sizeForTest(context));
        Thread.sleep(450);
        assertEquals(List.of(), server.sentText);
        try {
            WebSocketRouteDsl.on(context).delay("wss://mock/lifecycle-late")
                    .pageToServer().whenAny().delayMs(10).register();
            fail("Context 关闭清理后不得再登记新的 DELAY 规则");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("closing or closed"));
        }
    }

    private static void awaitTrue(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("condition not met within " + timeoutMs + "ms");
            }
            Thread.sleep(10);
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
        private final List<String> sentText = new CopyOnWriteArrayList<>();
        private final List<byte[]> sentBinary = new CopyOnWriteArrayList<>();
        private final List<CloseOptions> closes = new CopyOnWriteArrayList<>();
        private FakeRoute server;
        private Consumer<WebSocketFrame> onMessage;
        private BiConsumer<Integer, String> onClose;

        private FakeRoute(String url) {
            this.url = url;
        }

        @Override
        public void close(CloseOptions options) {
            closes.add(options);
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
            return List.of();
        }
    }
}