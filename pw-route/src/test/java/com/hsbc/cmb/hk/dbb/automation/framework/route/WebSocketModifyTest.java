package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandleRegistry;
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

/** WebSocket MODIFY：声明式双向改写/丢弃/透传、规则顺序、fail-open、生命周期；不使用 Mockito。 */
public class WebSocketModifyTest {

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
        WebSocketModifyHandleRegistry.clearContext(context);
        WebSocketEvidenceRegistry.clearContext(context);
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void pageToServerReplacesMatchingTextAndForwardsOthers() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/modify")
                .pageToServer()
                    .whenTextContains("ping")
                    .replaceText("hello from modify")
                .register();
        assertEquals(1, WebSocketModifyHandleRegistry.sizeForTest(context));
        assertEquals(1, handle.ruleCount());

        FakeRoute page = new FakeRoute("wss://mock/modify");
        FakeRoute server = new FakeRoute("wss://mock/modify");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("ping-1"));
        page.onMessage.accept(textFrame("other"));

        assertEquals(List.of("hello from modify", "other"), server.sentText);
        assertEquals(1, handle.modifiedCount());
        assertEquals(0, handle.droppedCount());
        handle.assertNoFailures();
    }

    @Test
    public void serverToPageSupportsComputedReplacement() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/server")
                .serverToPage()
                    .whenTextContains("secret")
                    .replaceText(frame -> frame.text().replace("secret", "***"))
                .register();
        FakeRoute page = new FakeRoute("wss://mock/server");
        FakeRoute server = new FakeRoute("wss://mock/server");
        page.server = server;
        guard.open(page);

        server.onMessage.accept(textFrame("token=secret-1"));

        assertEquals(List.of("token=***-1"), page.sentText);
        assertEquals(1, handle.modifiedCount());
    }

    @Test
    public void dropStopsForwarding() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/drop")
                .pageToServer()
                    .whenTextEquals("drop-me")
                    .drop()
                .register();
        FakeRoute page = new FakeRoute("wss://mock/drop");
        FakeRoute server = new FakeRoute("wss://mock/drop");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("drop-me"));
        page.onMessage.accept(textFrame("keep-me"));

        assertEquals(List.of("keep-me"), server.sentText);
        assertEquals(1, handle.droppedCount());
        assertEquals(0, handle.modifiedCount());
    }

    @Test
    public void binaryFrameReplacementUsesExactBytes() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify(Pattern.compile("wss://mock/binary/.*"))
                .pageToServer()
                    .whenBinaryEquals(new byte[] {1, 2})
                    .replaceBinary(new byte[] {9, 8})
                .register();
        FakeRoute page = new FakeRoute("wss://mock/binary/1");
        FakeRoute server = new FakeRoute("wss://mock/binary/1");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(binaryFrame(new byte[] {1, 2}));

        assertEquals(1, server.sentBinary.size());
        assertArrayEquals(new byte[] {9, 8}, server.sentBinary.get(0));
        assertEquals(1, handle.modifiedCount());
    }

    @Test
    public void firstMatchingRuleWins() {
        WebSocketRouteDsl.on(context)
                .modify("wss://mock/order")
                .pageToServer()
                    .whenTextContains("a")
                    .replaceText("first")
                .pageToServer()
                    .whenTextContains("a")
                    .replaceText("second")
                .register();
        FakeRoute page = new FakeRoute("wss://mock/order");
        FakeRoute server = new FakeRoute("wss://mock/order");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("a"));

        assertEquals(List.of("first"), server.sentText);
    }

    @Test
    public void failingReplacementFailsOpenAndForwardsOriginal() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/fail-open")
                .pageToServer()
                    .whenTextContains("ping")
                    .replaceText(frame -> null)
                .register();
        FakeRoute page = new FakeRoute("wss://mock/fail-open");
        FakeRoute server = new FakeRoute("wss://mock/fail-open");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("ping"));

        assertEquals("动作失败必须 fail-open 透传原帧", List.of("ping"), server.sentText);
        assertEquals(1, handle.failureCount());
        try {
            handle.assertNoFailures();
            fail("fail-open 次数 > 0 时 assertNoFailures 必须失败");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("failed open"));
        }
    }

    @Test
    public void closeStopsModifyingButKeepsForwardingOriginal() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/closed")
                .pageToServer()
                    .whenTextContains("ping")
                    .replaceText("modified")
                .register();
        FakeRoute page = new FakeRoute("wss://mock/closed");
        FakeRoute server = new FakeRoute("wss://mock/closed");
        page.server = server;
        guard.open(page);

        handle.close();
        assertFalse(handle.isActive());
        assertEquals(0, WebSocketModifyHandleRegistry.sizeForTest(context));

        page.onMessage.accept(textFrame("ping"));

        assertEquals(List.of("ping"), server.sentText);
        assertEquals(0, handle.modifiedCount());
    }

    @Test
    public void registerWithoutRulesFailsFast() {
        try {
            WebSocketRouteDsl.on(context).modify("wss://mock/empty").register();
            fail("无规则 MODIFY 必须 fail-fast");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("at least one rule"));
        }
    }

    @Test
    public void lifecycleClearContextClosesModifyAndRejectsLateRegistration() {
        WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
                .modify("wss://mock/lifecycle")
                .pageToServer()
                    .whenAny()
                    .forward()
                .register();
        assertEquals(1, WebSocketModifyHandleRegistry.sizeForTest(context));

        new WebSocketLifecycleImpl().clearContext(context);

        assertFalse(handle.isActive());
        assertEquals(0, WebSocketModifyHandleRegistry.sizeForTest(context));
        try {
            WebSocketRouteDsl.on(context).modify("wss://mock/lifecycle-late")
                    .pageToServer().whenAny().forward().register();
            fail("Context 关闭清理后不得再登记新的 MODIFY 规则");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("closing or closed"));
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
        private final List<String> sentText = new CopyOnWriteArrayList<>();
        private final List<byte[]> sentBinary = new CopyOnWriteArrayList<>();
        private FakeRoute server;
        private Consumer<WebSocketFrame> onMessage;

        private FakeRoute(String url) {
            this.url = url;
        }

        @Override
        public void close(CloseOptions options) {
        }

        @Override
        public WebSocketRoute connectToServer() {
            return server;
        }

        @Override
        public void onClose(BiConsumer<Integer, String> handler) {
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