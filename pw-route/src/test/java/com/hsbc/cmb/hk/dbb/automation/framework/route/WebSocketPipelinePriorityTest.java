package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketConnectionView;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandler;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockOptions;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockReply;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketFrameView;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteConflictException;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketAction;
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

/**
 * 单 Dispatcher 与能力优先级管线测试（不依赖 Mockito）：
 * 同作用域只注册一次原生 routeWebSocket；MODIFY -> DELAY -> MONITOR -> MOCK/上游；
 * MOCK 生成帧也经过同一管线。
 */
public class WebSocketPipelinePriorityTest {

    private FakeGuard guard;
    private BrowserContext context;
    private final List<Consumer<BrowserContext>> closeHandlers = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() {
        guard = new FakeGuard();
        GuardedDriverCallRegistry.setInstance(guard);
        closeHandlers.clear();
        context = fakeContext();
        WebSocketEvidenceRegistry.clearContext(context);
    }

    @After
    public void tearDown() {
        WebSocketMockHandleRegistry.clearContext(context);
        WebSocketMonitorHandleRegistry.clearContext(context);
        WebSocketModifyHandleRegistry.clearContext(context);
        WebSocketDelayHandleRegistry.clearContext(context);
        WebSocketEvidenceRegistry.clearContext(context);
        GuardedDriverCallRegistry.reset();
    }

    @Test
    public void singleNativeHandlerIsReusedAcrossCapabilitiesAndClearRules() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/one").expectAnyFrame().register();
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/two").pageToServer().whenAny().forward().register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/three").pageToServer().whenAny().delayMs(0).register();
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/four", WebSocketMockOptions.DEFAULT);

        assertEquals("同 context 多次注册只能共享一个原生 routeWebSocket",
                1, guard.registerCalls);
        assertNotNull(monitor);
        assertNotNull(modify);
        assertNotNull(delay);
        assertNotNull(mock);

        assertEquals(4, RouteDsl.on(context).websocket().clearRules());
        WebSocketRouteDsl.on(context).monitor("wss://mock/five").expectAnyFrame().register();
        assertEquals("clearRules 后重新注册不得重复累积原生 handler",
                1, guard.registerCalls);
    }

    @Test
    public void modifyDelayMonitorComposeInFixedOrder() {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/compose")
                .pageToServer().whenTextEquals("ping").replaceText("pong")
                .register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/compose")
                .pageToServer().whenTextEquals("pong").delayMs(80)
                .register();
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/compose")
                .expectTextEquals("pong")
                .direction(com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDirection.PAGE_TO_SERVER)
                .timeoutMs(2000)
                .register();

        FakeRoute page = new FakeRoute("wss://mock/compose");
        FakeRoute server = new FakeRoute("wss://mock/compose");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("ping"));
        assertTrue("DELAY 阶段必须先挂起帧，不能立即发送", server.sentText.isEmpty());
        assertEquals(1, delay.pendingDelayedFrames());

        WebSocketFrameView matched = monitor.awaitMatch();
        assertEquals("pong", matched.text());
        awaitSent(server.sentText, 1);
        assertEquals(List.of("pong"), server.sentText);
        assertEquals(1, modify.modifiedCount());
        assertEquals(1, delay.delayedCount());
        assertEquals(1, monitor.matchedCount());
        modify.assertNoFailures();
        delay.assertNoFailures();
        monitor.assertNoFailures();
    }

    @Test
    public void modifyDropStopsDeliveryToDelayMonitorAndUpstream() throws Exception {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/drop")
                .pageToServer().whenTextEquals("blocked").drop()
                .register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/drop")
                .pageToServer().whenAny().delayMs(50)
                .register();
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/drop").expectTextEquals("blocked").timeoutMs(500).register();

        FakeRoute page = new FakeRoute("wss://mock/drop");
        FakeRoute server = new FakeRoute("wss://mock/drop");
        page.server = server;
        guard.open(page);

        page.onMessage.accept(textFrame("blocked"));
        Thread.sleep(120);

        assertTrue(server.sentText.isEmpty());
        assertEquals(1, modify.droppedCount());
        assertEquals(0, delay.delayedCount());
        assertEquals(0, monitor.frameCount());
        modify.assertNoFailures();
        delay.assertNoFailures();
        monitor.assertNoFailures();
    }

    @Test
    public void mockGeneratedFramesFlowThroughModifyAndMonitorBeforePage() {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/mock-pipeline")
                .serverToPage().whenTextEquals("raw").replaceText("clean")
                .register();
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/mock-pipeline")
                .expectTextEquals("clean")
                .timeoutMs(1000)
                .register();
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/mock-pipeline",
                        WebSocketMockOptions.builder().textFrame("raw").build());

        FakeRoute page = new FakeRoute("wss://mock/mock-pipeline");
        guard.open(page);

        assertEquals(List.of("clean"), page.sentText);
        assertEquals(1, modify.modifiedCount());
        assertEquals(1, monitor.matchedCount());
        assertEquals("clean", monitor.lastMatch().text());
        mock.assertNoFailures();
        modify.assertNoFailures();
        monitor.assertNoFailures();
    }

    @Test
    public void mockHandlerRunsAtUpstreamAndRepliesReturnThroughSamePipeline() {
        List<String> handlerSaw = new CopyOnWriteArrayList<>();
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/mock-reply")
                .pageToServer().whenTextEquals("hi").replaceText("HELLO")
                .serverToPage().whenTextEquals("raw-reply").replaceText("clean-reply")
                .register();
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/mock-reply")
                .expectTextEquals("clean-reply")
                .timeoutMs(1000)
                .register();
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/mock-reply", frame -> {
                    handlerSaw.add(frame.text());
                    return WebSocketMockReply.of(WebSocketAction.sendText("raw-reply"));
                });

        FakeRoute page = new FakeRoute("wss://mock/mock-reply");
        guard.open(page);

        page.onMessage.accept(textFrame("hi"));

        assertEquals("MOCK handler 应看到 MODIFY 后的页面帧", List.of("HELLO"), handlerSaw);
        assertEquals("MOCK 回复应经 MODIFY -> MONITOR 后到达页面", List.of("clean-reply"), page.sentText);
        assertEquals(2, modify.modifiedCount());
        assertEquals(1, monitor.matchedCount());
        mock.assertNoFailures();
        modify.assertNoFailures();
        monitor.assertNoFailures();
    }

    @Test
    public void serverToPageFramesUseSameStageOrderAsPageToServer() {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/downstream")
                .serverToPage().whenTextEquals("srv-raw").replaceText("srv-mod")
                .register();
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/downstream")
                .expectTextEquals("srv-mod")
                .timeoutMs(1000)
                .register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/downstream")
                .serverToPage().whenTextEquals("srv-mod").delayMs(60)
                .register();

        FakeRoute page = new FakeRoute("wss://mock/downstream");
        FakeRoute server = new FakeRoute("wss://mock/downstream");
        page.server = server;
        guard.open(page);
        assertNotNull("真实上游应注册 server onMessage", server.onMessage);

        server.onMessage.accept(textFrame("srv-raw"));
        assertTrue("DELAY 在 MODIFY 之后、MONITOR 之前，必须挂起已改写帧", page.sentText.isEmpty());
        assertEquals(1, delay.pendingDelayedFrames());

        WebSocketFrameView matched = monitor.awaitMatch();
        assertEquals("srv-mod", matched.text());
        awaitSent(page.sentText, 1);
        assertEquals(List.of("srv-mod"), page.sentText);
        assertEquals(1, modify.modifiedCount());
        assertEquals(1, delay.delayedCount());
        assertEquals(1, monitor.matchedCount());
    }

    @Test
    public void closePropagatesThroughPipelineAndCancelsPendingDelayFrames() {
        WebSocketModifyHandle modify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/close-chain")
                .pageToServer().whenAny().forward()
                .register();
        WebSocketDelayHandle delay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/close-chain")
                .pageToServer().whenAny().delayMs(500)
                .register();

        FakeRoute page = new FakeRoute("wss://mock/close-chain");
        FakeRoute server = new FakeRoute("wss://mock/close-chain");
        page.server = server;
        guard.open(page);
        page.onMessage.accept(textFrame("slow-frame"));
        assertEquals(1, delay.pendingDelayedFrames());

        page.deliverClose(1000, "page-bye");
        assertEquals("页面关闭应沿管线传播到真实上游", List.of("page-bye"), server.closes);
        assertEquals("关闭连接必须取消待发送延迟帧", 0, delay.pendingDelayedFrames());
        assertEquals(0, modify.droppedCount());

        FakeRoute page2 = new FakeRoute("wss://mock/close-chain");
        FakeRoute server2 = new FakeRoute("wss://mock/close-chain");
        page2.server = server2;
        guard.open(page2);
        server2.deliverClose(4000, "server-bye");
        assertEquals("上游关闭应沿同一优先级反向传播到页面", List.of("server-bye"), page2.closes);
    }

    @Test
    public void sameCapabilityOverlapFailsFastAndCloseAllowsReRegistration() {
        WebSocketModifyHandle firstModify = WebSocketRouteDsl.on(context)
                .modify("wss://mock/conflict")
                .pageToServer().whenAny().forward().register();
        try {
            WebSocketRouteDsl.on(context)
                    .modify("wss://mock/conflict")
                    .pageToServer().whenAny().forward().register();
            org.junit.Assert.fail("同能力 MODIFY 重叠必须注册阶段 fail-fast");
        } catch (WebSocketRouteConflictException expected) {
            assertTrue(expected.getMessage().contains("modify"));
        }

        WebSocketDelayHandle firstDelay = WebSocketRouteDsl.on(context)
                .delay("wss://mock/conflict-delay")
                .pageToServer().whenAny().delayMs(1).register();
        try {
            WebSocketRouteDsl.on(context)
                    .delay("wss://mock/conflict-delay")
                    .pageToServer().whenAny().delayMs(1).register();
            org.junit.Assert.fail("同能力 DELAY 重叠必须注册阶段 fail-fast");
        } catch (WebSocketRouteConflictException expected) {
            assertTrue(expected.getMessage().contains("delay"));
        }

        WebSocketMonitorHandle monitorA = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/monitor-multi").expectAnyFrame().register();
        WebSocketMonitorHandle monitorB = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/monitor-multi").expectAnyFrame().register();
        assertTrue("MONITOR 只读，同 URL 多句柄应允许并存", monitorA.isActive() && monitorB.isActive());

        firstModify.close();
        assertTrue("关闭旧句柄后同一能力应允许重新注册",
                WebSocketRouteDsl.on(context)
                        .modify("wss://mock/conflict")
                        .pageToServer().whenAny().forward().register().isActive());
        firstDelay.close();
        assertTrue(WebSocketRouteDsl.on(context)
                .delay("wss://mock/conflict-delay")
                .pageToServer().whenAny().delayMs(1).register().isActive());
    }

    @Test
    public void sameCapabilityConflictDetectsNormalizedAndOverlappingGlobForms() {
        WebSocketModifyHandle star = WebSocketRouteDsl.on(context)
                .modify("/ws/*")
                .pageToServer().whenAny().forward().register();
        assertConflict("单星号重叠必须 fail-fast", "modify", () -> WebSocketRouteDsl.on(context)
                .modify("/ws/echo").pageToServer().whenAny().forward().register());
        star.close();

        WebSocketModifyHandle legacy = WebSocketRouteDsl.on(context)
                .modify("**/ws/legacy")
                .pageToServer().whenAny().forward().register();
        assertConflict("旧式 ** 前缀与路径模式重叠必须 fail-fast", "modify", () -> WebSocketRouteDsl.on(context)
                .modify("/ws/legacy").pageToServer().whenAny().forward().register());
        legacy.close();

        WebSocketModifyHandle path = WebSocketRouteDsl.on(context)
                .modify("/ws/full")
                .pageToServer().whenAny().forward().register();
        assertConflict("路径模式与完整 URL 模式重叠必须 fail-fast", "modify", () -> WebSocketRouteDsl.on(context)
                .modify("ws://127.0.0.1:8900/ws/full")
                .pageToServer().whenAny().forward().register());
        path.close();

        WebSocketModifyHandle crossWildcard = WebSocketRouteDsl.on(context)
                .modify("/ws/*/echo")
                .pageToServer().whenAny().forward().register();
        assertConflict("任意位置通配的 glob 交集必须 fail-fast", "modify", () -> WebSocketRouteDsl.on(context)
                .modify("/ws/foo/*")
                .pageToServer().whenAny().forward().register());
        crossWildcard.close();

        WebSocketModifyHandle regex = WebSocketRouteDsl.on(context)
                .modify(Pattern.compile(".*/ws/regex-a.*"))
                .pageToServer().whenAny().forward().register();
        assertConflict("涉及正则的同能力注册按保守策略 fail-fast", "modify",
                () -> WebSocketRouteDsl.on(context)
                        .modify(Pattern.compile(".*/ws/regex-b.*"))
                        .pageToServer().whenAny().forward().register());
        regex.close();

        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("/ws/mock/*", WebSocketMockOptions.DEFAULT);
        assertConflict("MOCK 路径通配与具体路径重叠必须 fail-fast", "mock", () -> WebSocketRouteDsl.on(context)
                .mock("/ws/mock/echo", WebSocketMockOptions.DEFAULT));
        mock.close();

        WebSocketModifyHandle one = WebSocketRouteDsl.on(context)
                .modify("/ws/one").pageToServer().whenAny().forward().register();
        WebSocketModifyHandle two = WebSocketRouteDsl.on(context)
                .modify("/ws/two").pageToServer().whenAny().forward().register();
        assertTrue("不重叠的同能力规则应允许并存", one.isActive() && two.isActive());
        one.close();
        two.close();
    }

    private static void assertConflict(String message, String kind, Runnable registration) {
        try {
            registration.run();
            org.junit.Assert.fail(message);
        } catch (WebSocketRouteConflictException expected) {
            assertTrue(message + "，实际=" + expected.getMessage(), expected.getMessage().contains(kind));
        }
    }

    @Test
    public void invalidStringGlobFailsAtRegistrationAndDoesNotPoisonRuntime() {
        try {
            WebSocketRouteDsl.on(context).monitor("wss://mock/{bad").expectAnyFrame().register();
            org.junit.Assert.fail("非法 String glob 必须在注册阶段 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unmatched"));
        }
        assertEquals("非法规则必须在创建运行时与原生 dispatcher 前失败", 0, guard.registerCalls);

        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/valid").expectTextEquals("ok").timeoutMs(1000).register();
        assertEquals("合法注册只创建唯一原生 dispatcher", 1, guard.registerCalls);
        FakeRoute page = new FakeRoute("wss://mock/valid");
        page.server = new FakeRoute("wss://mock/valid");
        guard.open(page);
        page.onMessage.accept(textFrame("ok"));
        assertEquals("ok", monitor.awaitMatch().text());
    }

    @Test
    public void pathGlobWithoutDoubleStarMatchesAnyHostAndQuery() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("/ws/path-only")
                .expectTextEquals("ok")
                .timeoutMs(1000)
                .register();
        FakeRoute page = new FakeRoute("ws://127.0.0.1:8900/ws/path-only?token=abc");
        page.server = new FakeRoute("ws://127.0.0.1:8900/ws/path-only?token=abc");
        guard.open(page);
        page.onMessage.accept(textFrame("ok"));
        assertEquals("ok", monitor.awaitMatch().text());
        monitor.assertNoFailures();
    }

    @Test
    public void contextCloseHookClearsRuntimeHandlesAndRejectsLateRegistration() {
        WebSocketMonitorHandle monitor = WebSocketRouteDsl.on(context)
                .monitor("wss://mock/context-close").expectAnyFrame().register();
        assertTrue(monitor.isActive());
        assertEquals("首次建 runtime 应挂接一次 Context onClose 清理钩子", 1, closeHandlers.size());

        for (Consumer<BrowserContext> handler : closeHandlers) {
            handler.accept(context);
        }

        assertFalse("Context 直接 close 时自动钩子必须关闭句柄", monitor.isActive());
        assertEquals(0, WebSocketRouteDsl.clearRules(context));
        try {
            WebSocketRouteDsl.on(context).monitor("wss://mock/after-close").expectAnyFrame().register();
            org.junit.Assert.fail("Context 关闭钩子触发后必须拒绝迟到注册");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("closed"));
        }
    }

    @Test
    public void mockConnectToServerBuffersFirstFrameUntilHandlerListenerAttached() {
        List<String> handlerSaw = new CopyOnWriteArrayList<>();
        List<WebSocketConnectionView> serverViews = new CopyOnWriteArrayList<>();
        FakeRoute page = new FakeRoute("wss://mock/page-request", "page-proto");
        FakeRoute server = new FakeRoute("wss://upstream/real", "server-proto");
        page.server = server;
        server.immediateOnMessage = textFrame("first-from-server");

        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/page-request", new WebSocketMockHandler() {
                    @Override
                    public WebSocketMockReply onMessage(WebSocketFrameView frame) {
                        return null;
                    }

                    @Override
                    public WebSocketMockReply onServerMessage(WebSocketConnectionView connection,
                                                              WebSocketFrameView frame) {
                        serverViews.add(connection);
                        handlerSaw.add(frame.text());
                        return null;
                    }
                }, WebSocketMockOptions.builder().connectToServer(true).build());

        guard.open(page);

        assertEquals("服务端握手首帧不能绕过 Mock handler", List.of("first-from-server"), handlerSaw);
        assertEquals(List.of("first-from-server"), page.sentText);
        assertEquals("server→page 回调必须使用上游连接元数据快照", 1, serverViews.size());
        assertEquals("wss://upstream/real", serverViews.get(0).url());
        assertEquals(List.of("server-proto"), serverViews.get(0).protocols());
        mock.assertNoFailures();
    }

    @Test
    public void mockConnectFailureFailsOpenAndDoesNotPublishUpstreamMetadata() {
        FakeRoute page = new FakeRoute("wss://mock/connect-fail", "page-proto");
        page.server = null;
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/connect-fail", WebSocketMockOptions.builder().connectToServer(true).build());

        guard.open(page);

        assertTrue("上游 connectToServer 失败必须记录 fail-open，不能伪装成已连接",
                mock.failureCount() > 0);
        assertTrue(mock.failures().stream().anyMatch(text -> text.contains("connectToServer")));
        assertTrue("失败后不应向页面发送任何伪造帧", page.sentText.isEmpty());
    }

    @Test
    public void mockServerCloseNotifiesHandlerAndPageOnce() {
        List<String> handlerCloses = new CopyOnWriteArrayList<>();
        WebSocketMockHandler handler = new WebSocketMockHandler() {
            @Override
            public WebSocketMockReply onMessage(WebSocketFrameView frame) {
                return null;
            }

            @Override
            public void onClose(int code, String reason) {
                handlerCloses.add(code + ":" + reason);
            }
        };
        FakeRoute page = new FakeRoute("wss://mock/server-close");
        FakeRoute server = new FakeRoute("wss://mock/server-close");
        page.server = server;
        WebSocketMockHandle mock = WebSocketRouteDsl.on(context)
                .mock("wss://mock/server-close", handler,
                        WebSocketMockOptions.builder().connectToServer(true).build());
        guard.open(page);

        server.deliverClose(4001, "srv-bye");
        server.deliverClose(4001, "srv-bye");

        assertEquals("服务端主动关闭应只通知业务 onClose 一次", List.of("4001:srv-bye"), handlerCloses);
        assertEquals("服务端主动关闭应关闭页面且不重复", List.of("srv-bye"), page.closes);
        mock.assertNoFailures();
    }

    private static void awaitSent(List<String> sent, int expectedSize) {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (sent.size() < expectedSize && System.nanoTime() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private BrowserContext fakeContext() {
        return (BrowserContext) Proxy.newProxyInstance(
                WebSocketPipelinePriorityTest.class.getClassLoader(),
                new Class<?>[] {BrowserContext.class},
                (proxy, method, args) -> {
                    if ("onClose".equals(method.getName()) && args != null && args.length == 1) {
                        @SuppressWarnings("unchecked")
                        Consumer<BrowserContext> handler = (Consumer<BrowserContext>) args[0];
                        closeHandlers.add(handler);
                        return null;
                    }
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
        private int registerCalls;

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
            registerCalls++;
            this.handler = routeHandler;
        }

        @Override
        public void routeWebSocket(Object target, Pattern urlPattern, Consumer<Object> routeHandler) {
            registerCalls++;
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
        private WebSocketFrame immediateOnMessage;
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

        void deliverClose(int code, String reason) {
            if (onClose != null) {
                onClose.accept(code, reason);
            }
        }

        @Override
        public void onMessage(Consumer<WebSocketFrame> handler) {
            this.onMessage = handler;
            WebSocketFrame immediate = immediateOnMessage;
            if (immediate != null) {
                immediateOnMessage = null;
                handler.accept(immediate);
            }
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