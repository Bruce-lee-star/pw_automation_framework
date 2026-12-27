package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketAction;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketBinaryFrame;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketConnectionView;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayRuleDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDirection;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketFrameView;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandler;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockOptions;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockReply;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyRuleDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteConflictException;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WebSocketRoute 受控 mock 的行为与架构测试。
 */
public class WebSocketRouteMockTest {

    private GuardedDriverCall guard;
    private WebSocketRoute connectedServerRoute;
    private final List<BrowserContext> contexts = new ArrayList<>();

    @Before
    public void setUp() {
        guard = mock(GuardedDriverCall.class);
        GuardedDriverCallRegistry.setInstance(guard);
    }

    @After
    public void tearDown() {
        for (BrowserContext context : contexts) {
            WebSocketMockHandleRegistry.clearContext(context);
            WebSocketEvidenceRegistry.clearContext(context);
        }
        ReportingBridgeRegistry.install(null);
        GuardedDriverCallRegistry.reset();
    }

    /** 注册必须经 GuardedDriverCall；静态帧按文本→二进制顺序发送，connectToServer 在帧之前。 */
    @Test
    public void staticFramesAndConnectToServerAreMappedThroughGuardedDriverCall() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        String glob = "wss://mock/static";
        WebSocketMockOptions options = WebSocketMockOptions.builder()
                .connectToServer(true)
                .textFrame("one")
                .binaryFrame(WebSocketBinaryFrame.of(new byte[] {1, 2}))
                .build();

        register(context, glob, options, null, route);

        ArgumentCaptor<Consumer<Object>> captor = routeHandlerCaptor();
        verify(guard).routeWebSocket(eq(context), any(Pattern.class), captor.capture());

        ArgumentCaptor<byte[]> binaryCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(route).connectToServer();
        verify(route).send("one");
        verify(route).send(binaryCaptor.capture());
        assertArrayEquals(new byte[] {1, 2}, binaryCaptor.getValue());
    }

    /** 动态 handler 的 reply 映射；静态 connectToServer + 动态 connectToServer 只调用一次。 */
    @Test
    public void dynamicReplyIsMappedAndConnectToServerIsCalledOnce() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        AtomicReference<WebSocketFrameView> seen = new AtomicReference<>();
        WebSocketMockHandler handler = frame -> {
            seen.set(frame);
            return WebSocketMockReply.of(
                    WebSocketAction.sendText("ack"),
                    WebSocketAction.connectToServer());
        };
        WebSocketMockOptions options = WebSocketMockOptions.builder().connectToServer(true).build();

        register(context, "wss://mock/dynamic", options, handler, route);

        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("hello");
        onMessageConsumer(route).accept(frame);

        verify(route).send("ack");
        verify(route, times(1)).connectToServer();
        assertNotNull(seen.get());
        assertEquals("hello", seen.get().text());
        assertFalse(seen.get().isBinary());
    }

    /** server → page 帧用 server-side 连接视图回调；未显式回复时框架补做默认转发到页面。 */
    @Test
    public void serverMessagesUseConnectionViewAndForwardToPageByDefault() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        WebSocketRoute server = connectedServerRoute;
        when(route.protocols()).thenReturn(List.of("chat.v2"));
        when(server.url()).thenReturn("wss://mock/server");
        when(server.protocols()).thenReturn(List.of("chat.v2"));
        AtomicReference<WebSocketConnectionView> seen = new AtomicReference<>();
        WebSocketMockHandler handler = new WebSocketMockHandler() {
            @Override
            public WebSocketMockReply onMessage(WebSocketFrameView frame) {
                return null;
            }

            @Override
            public WebSocketMockReply onServerMessage(WebSocketConnectionView connection, WebSocketFrameView frame) {
                seen.set(connection);
                return null;
            }
        };

        register(context, "wss://mock/server", WebSocketMockOptions.builder().connectToServer(true).build(),
                handler, route);
        WebSocketFrame serverFrame = mock(WebSocketFrame.class);
        when(serverFrame.text()).thenReturn("from-server");
        onMessageConsumer(server).accept(serverFrame);

        verify(route).send("from-server");
        assertNotNull(seen.get());
        assertEquals("wss://mock/server", seen.get().url());
        assertEquals(List.of("chat.v2"), seen.get().protocols());
    }

    /** page → server 帧可用显式 SERVER 目标发到真实服务端，不误发回页面。 */
    @Test
    public void pageMessagesCanTargetServerExplicitly() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        WebSocketRoute server = connectedServerRoute;
        WebSocketMockHandler handler = frame -> WebSocketMockReply.of(
                WebSocketAction.sendTextToServer("to-server"),
                WebSocketAction.sendBinaryToServer(new byte[] {7}));

        register(context, "wss://mock/to-server", WebSocketMockOptions.builder().connectToServer(true).build(),
                handler, route);
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("from-page");
        onMessageConsumer(route).accept(frame);

        verify(server).send("to-server");
        ArgumentCaptor<byte[]> binaryCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(server).send(binaryCaptor.capture());
        assertArrayEquals(new byte[] {7}, binaryCaptor.getValue());
        verify(route, never()).send("to-server");
    }

    /** 证据冲刷使用注册时捕获的 outcomeId；冲刷线程无上下文时也不写错用例。 */
    @Test
    public void evidenceFlushUsesCapturedOutcomeId() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        AtomicReference<String> currentOutcome = new AtomicReference<>("captured-case");
        AtomicReference<String> explicitOutcome = new AtomicReference<>();
        AtomicReference<String> implicitText = new AtomicReference<>();
        ReportingBridgeRegistry.install(new ReportingBridge() {
            @Override
            public String currentOutcomeId() {
                return currentOutcome.get();
            }

            @Override
            public void attachEvidence(String text) {
                implicitText.set(text);
            }

            @Override
            public void attachEvidence(String outcomeId, String text) {
                explicitOutcome.set(outcomeId);
            }
        });
        WebSocketMockHandler handler = frame -> WebSocketMockReply.of(WebSocketAction.sendText("ack"));

        register(context, "wss://mock/outcome", WebSocketMockOptions.DEFAULT, handler, route);
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("hello");
        onMessageConsumer(route).accept(frame);

        currentOutcome.set(null);
        WebSocketEvidenceRegistry.flush(context);

        assertEquals("captured-case", explicitOutcome.get());
        assertNull(implicitText.get());
    }

    /** clearContext 后迟到的回调即使持有旧 registry 引用也不得入队，杜绝无主证据。 */
    @Test
    public void lateEvidenceAfterClearIsRejected() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        AtomicReference<String> attached = new AtomicReference<>();
        ReportingBridgeRegistry.install(new ReportingBridge() {
            @Override
            public String currentOutcomeId() {
                return "late-case";
            }

            @Override
            public void attachEvidence(String outcomeId, String text) {
                attached.set(text);
            }
        });
        WebSocketEvidenceRegistry evidence = WebSocketEvidenceRegistry.forContext(context);
        WebSocketMockHandler handler = frame -> WebSocketMockReply.of(WebSocketAction.sendText("ack"));
        register(context, "wss://mock/late", WebSocketMockOptions.DEFAULT, handler, route);
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("before");
        onMessageConsumer(route).accept(frame);

        WebSocketEvidenceRegistry.clearContext(context);
        String flushed = attached.get();
        assertNotNull(flushed);

        evidence.recordIssue("wss://mock/late", new RuntimeException("late"));
        evidence.flush(null);
        assertEquals("关闭后不得再入队", 0, evidence.pendingCountForTest());
        assertEquals(flushed, attached.get());
    }

    /** reject 映射为 close(code, reason)，不发任何帧。 */
    @Test
    public void rejectMapsToCloseWithCodeAndReason() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        WebSocketMockOptions options = WebSocketMockOptions.builder()
                .reject(true)
                .closeCode(1008)
                .closeReason("blocked")
                .build();

        register(context, "wss://mock/reject", options, null, route);

        ArgumentCaptor<WebSocketRoute.CloseOptions> closeCaptor =
                ArgumentCaptor.forClass(WebSocketRoute.CloseOptions.class);
        verify(route).close(closeCaptor.capture());
        assertEquals(Integer.valueOf(1008), closeCaptor.getValue().code);
        assertEquals("blocked", closeCaptor.getValue().reason);
        verify(route, never()).send(anyString());
    }

    @Test
    public void connectPolicyBlocksDisallowedServerConnectionAndRecordsFailure() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        when(route.url()).thenReturn("wss://evil.example.org/socket");
        when(route.protocols()).thenReturn(List.of());
        WebSocketMockOptions options = WebSocketMockOptions.builder()
                .connectToServer(true)
                .connectPolicy(url -> url.startsWith("wss://sandbox.example.com/"))
                .closeReason("blocked")
                .build();

        WebSocketMockHandle handle = register(context, "wss://**", options, null, route);

        verify(route, never()).connectToServer();
        ArgumentCaptor<WebSocketRoute.CloseOptions> closeCaptor =
                ArgumentCaptor.forClass(WebSocketRoute.CloseOptions.class);
        verify(route).close(closeCaptor.capture());
        assertEquals("blocked", closeCaptor.getValue().reason);
        assertEquals(1, handle.failureCount());
        assertTrue(handle.failures().get(0).contains("connectPolicy"));
        try {
            handle.assertNoFailures();
            fail("策略拒绝必须计入 fail-open 可观测性");
        } catch (AssertionError expected) {
            assertTrue(expected.getMessage().contains("failed open 1 time(s)"));
        }
    }

    @Test
    public void overlappingWebSocketGlobsFailFast() {
        BrowserContext context = context();
        WebSocketRouteDsl.on(context).mock("wss://mock/ws/**", WebSocketMockOptions.DEFAULT);
        try {
            WebSocketRouteDsl.on(context).mock("wss://mock/ws/chat", WebSocketMockOptions.DEFAULT);
            fail("重叠 MOCK 必须注册阶段 fail-fast");
        } catch (WebSocketRouteConflictException expected) {
            assertTrue(expected.getMessage().contains("wss://mock/ws"));
        }
        assertEquals(1, WebSocketMockHandleRegistry.sizeForTest(context));
        assertTrue(WebSocketMockHandleRegistry.diagnoseConflicts(context).isEmpty());
        assertTrue(WebSocketMockHandleRegistry.diagnoseConflicts(mock(BrowserContext.class)).isEmpty());
    }

    /** 业务 handler 异常 fail-open：不发帧、不外抛。 */
    @Test
    public void handlerExceptionFailsOpen() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        WebSocketMockHandler handler = frame -> {
            throw new IllegalStateException("boom");
        };

        register(context, "wss://mock/failopen", WebSocketMockOptions.DEFAULT, handler, route);

        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("hello");
        onMessageConsumer(route).accept(frame);

        verify(route, never()).send(anyString());
    }

    /** handle.close() 后旧回调全部 no-op：不再调业务 handler、不再发帧。 */
    @Test
    public void staleHandlerIsNoOpAfterHandleClose() {
        BrowserContext context = context();
        WebSocketRoute firstRoute = route();
        WebSocketRoute secondRoute = route();
        String glob = "wss://mock/stale";
        AtomicInteger calls = new AtomicInteger();
        WebSocketMockHandler handler = frame -> {
            calls.incrementAndGet();
            return WebSocketMockReply.of(WebSocketAction.sendText("after"));
        };

        WebSocketMockHandle handle = register(context, glob, WebSocketMockOptions.DEFAULT, handler, firstRoute);
        Consumer<WebSocketFrame> firstOnMessage = onMessageConsumer(firstRoute);
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("hello");
        firstOnMessage.accept(frame);
        assertEquals(1, calls.get());
        verify(firstRoute).send("after");

        handle.close();
        assertFalse(handle.isActive());

        firstOnMessage.accept(frame);
        ArgumentCaptor<Consumer<Object>> routeCaptor = routeHandlerCaptor();
        verify(guard).routeWebSocket(eq(context), any(Pattern.class), routeCaptor.capture());
        routeCaptor.getValue().accept(secondRoute);
        assertEquals(1, calls.get());
        verify(secondRoute, never()).send(anyString());
        verify(firstRoute, times(1)).send("after");
    }

    /** clearContext 幂等逻辑注销全部 handle，不调用任何 unroute。 */
    @Test
    public void clearContextClosesAllHandlesWithoutUnroute() {
        BrowserContext context = context();
        WebSocketMockHandle first = WebSocketRouteDsl.on(context)
                .mock("wss://mock/one", WebSocketMockOptions.DEFAULT);
        WebSocketMockHandle second = WebSocketRouteDsl.on(context)
                .mock("wss://mock/two", WebSocketMockOptions.DEFAULT);

        assertEquals(2, WebSocketMockHandleRegistry.sizeForTest(context));
        assertEquals(2, WebSocketMockHandleRegistry.clearContext(context));
        assertFalse(first.isActive());
        assertFalse(second.isActive());
        assertEquals(0, WebSocketMockHandleRegistry.sizeForTest(context));
        assertEquals(0, WebSocketMockHandleRegistry.clearContext(context));
        verify(context, never()).unrouteAll();
        verify(context, never()).unroute(anyString());
    }

    /** 公开 DTO / handle / DSL 契约不得出现 Playwright 类型。 */
    @Test
    public void publicContractsDoNotExposePlaywrightTypes() {
        Class<?>[] contracts = {
                WebSocketFrameView.class,
                WebSocketConnectionView.class,
                WebSocketBinaryFrame.class,
                WebSocketAction.class,
                WebSocketAction.Kind.class,
                WebSocketAction.Target.class,
                WebSocketMockReply.class,
                WebSocketMockHandler.class,
                WebSocketMockOptions.class,
                WebSocketMockOptions.Builder.class,
                WebSocketMockHandle.class,
                WebSocketMonitorHandle.class,
                WebSocketMonitorDsl.class,
                WebSocketModifyHandle.class,
                WebSocketModifyDsl.class,
                WebSocketModifyRuleDsl.class,
                WebSocketDelayHandle.class,
                WebSocketDelayDsl.class,
                WebSocketDelayRuleDsl.class,
                WebSocketDirection.class,
                WebSocketRouteDsl.class
        };
        for (Class<?> contract : contracts) {
            for (Method method : contract.getMethods()) {
                assertNoPlaywrightType(method.getGenericReturnType(), contract + "#" + method.getName());
                for (Type parameter : method.getGenericParameterTypes()) {
                    assertNoPlaywrightType(parameter, contract + "#" + method.getName());
                }
            }
            for (Constructor<?> constructor : contract.getConstructors()) {
                for (Type parameter : constructor.getGenericParameterTypes()) {
                    assertNoPlaywrightType(parameter, contract + "::<init>");
                }
            }
            for (Field field : contract.getFields()) {
                assertNoPlaywrightType(field.getGenericType(), contract + "#" + field.getName());
            }
        }
    }

    /** 证据入队前脱敏；flush 走既有 attachEvidence(String) 签名且报告桥异常不外抛。 */
    @Test
    public void evidenceIsSanitizedAndFlushNeverThrows() {
        BrowserContext context = context();
        WebSocketRoute route = route();
        String url = "wss://mock/evidence?token=secretUrl";
        when(route.url()).thenReturn(url);
        AtomicReference<String> attached = new AtomicReference<>();
        ReportingBridgeRegistry.install(new ReportingBridge() {
            @Override
            public String currentOutcomeId() {
                return "evidence-case";
            }

            @Override
            public void attachEvidence(String outcomeId, String text) {
                attached.set(text);
            }

            @Override
            public void attachEvidence(String text) {
                attached.set(text);
            }
        });
        WebSocketMockHandler handler = frame -> WebSocketMockReply.of(
                WebSocketAction.sendText("{\"token\":\"secretBody\"}"));

        register(context, "wss://mock/evidence**", WebSocketMockOptions.DEFAULT, handler, route);
        WebSocketFrame frame = mock(WebSocketFrame.class);
        when(frame.text()).thenReturn("{\"token\":\"secretFrame\"}");
        onMessageConsumer(route).accept(frame);
        WebSocketEvidenceRegistry.flush(context);

        String attachedText = attached.get();
        assertNotNull(attachedText);
        assertTrue(attachedText.contains("WS frame"));
        assertFalse(attachedText.contains("secretUrl"));
        assertFalse(attachedText.contains("secretFrame"));
        assertFalse(attachedText.contains("secretBody"));

        ReportingBridgeRegistry.install(new ReportingBridge() {
            @Override
            public String currentOutcomeId() {
                return "evidence-case";
            }

            @Override
            public void attachEvidence(String outcomeId, String text) {
                throw new IllegalStateException("bridge down");
            }

            @Override
            public void attachEvidence(String text) {
                throw new IllegalStateException("bridge down");
            }
        });
        WebSocketEvidenceRegistry evidence = WebSocketEvidenceRegistry.forContext(context);
        evidence.recordIssue(url, new RuntimeException("boom"));
        evidence.flush(null);
    }

    private BrowserContext context() {
        BrowserContext context = mock(BrowserContext.class);
        contexts.add(context);
        return context;
    }

    private WebSocketRoute route() {
        WebSocketRoute route = mock(WebSocketRoute.class);
        connectedServerRoute = mock(WebSocketRoute.class);
        when(connectedServerRoute.url()).thenReturn("wss://mock/server");
        when(connectedServerRoute.protocols()).thenReturn(List.of());
        when(route.connectToServer()).thenReturn(connectedServerRoute);
        return route;
    }

    private WebSocketMockHandle register(BrowserContext context, String glob,
                                          WebSocketMockOptions options, WebSocketMockHandler handler,
                                          WebSocketRoute nativeRoute) {
        if (nativeRoute != null && nativeRoute.url() == null) {
            String sample = glob.contains("*") || glob.contains("?") || glob.contains("{")
                    ? "wss://mock/default" : glob;
            when(nativeRoute.url()).thenReturn(sample);
        }
        WebSocketMockHandle handle = handler == null
                ? WebSocketRouteDsl.on(context).mock(glob, options)
                : WebSocketRouteDsl.on(context).mock(glob, handler, options);
        if (nativeRoute != null) {
            // 捕获 GuardedDriverCall 注册的回调并模拟 WebSocket 建连，否则 handler 永远不会执行。
            ArgumentCaptor<Consumer<Object>> captor = routeHandlerCaptor();
            verify(guard).routeWebSocket(eq(context), any(Pattern.class), captor.capture());
            captor.getValue().accept(nativeRoute);
        }
        return handle;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Consumer<Object>> routeHandlerCaptor() {
        return ArgumentCaptor.forClass(Consumer.class);
    }

    @SuppressWarnings("unchecked")
    private Consumer<WebSocketFrame> onMessageConsumer(WebSocketRoute route) {
        ArgumentCaptor<Consumer<WebSocketFrame>> captor = ArgumentCaptor.forClass(Consumer.class);
        verify(route).onMessage(captor.capture());
        return captor.getValue();
    }

    private static void assertNoPlaywrightType(Type type, String location) {
        assertTrue(location + " exposes Playwright type: " + type, !containsPlaywrightType(type));
    }

    private static boolean containsPlaywrightType(Type type) {
        return containsPlaywrightType(type, new HashSet<>());
    }

    private static boolean containsPlaywrightType(Type type, Set<Type> visiting) {
        if (type == null || !visiting.add(type)) {
            return false;
        }
        if (type instanceof Class<?> clazz) {
            if (clazz.isArray()) {
                return containsPlaywrightType(clazz.getComponentType(), visiting);
            }
            return clazz.getName().startsWith("com.microsoft.playwright.");
        }
        if (type instanceof ParameterizedType parameterized) {
            if (containsPlaywrightType(parameterized.getRawType(), visiting)) {
                return true;
            }
            for (Type argument : parameterized.getActualTypeArguments()) {
                if (containsPlaywrightType(argument, visiting)) {
                    return true;
                }
            }
            return false;
        }
        if (type instanceof GenericArrayType array) {
            return containsPlaywrightType(array.getGenericComponentType(), visiting);
        }
        if (type instanceof WildcardType wildcard) {
            for (Type upper : wildcard.getUpperBounds()) {
                if (containsPlaywrightType(upper, visiting)) {
                    return true;
                }
            }
            for (Type lower : wildcard.getLowerBounds()) {
                if (containsPlaywrightType(lower, visiting)) {
                    return true;
                }
            }
            return false;
        }
        if (type instanceof TypeVariable<?> variable) {
            for (Type bound : variable.getBounds()) {
                if (containsPlaywrightType(bound, visiting)) {
                    return true;
                }
            }
        }
        return false;
    }
}
