package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 每个路由作用域（Page 目标统一规范化为所属 BrowserContext 级）唯一的 WebSocket 运行时。
 *
 * <p>Playwright 原生 {@code routeWebSocket} 只注册<b>一次</b>总 dispatcher，所有
 * MONITOR / MODIFY / DELAY / MOCK 规则都进入本运行时。四种能力固定优先级为
 * {@code MOCK > MODIFY > DELAY > MONITOR}：连接层 MOCK 决定是否替换真实上游，帧处理层按
 * {@code MODIFY -> DELAY -> MONITOR -> 出口} 执行，page→server 与 server→page 两个方向走同一阶段顺序；
 * MOCK 生成帧从管线入口进入，同样经过 MODIFY / DELAY / MONITOR 后再到页面。</p>
 *
 * <p>同能力重叠注册：MOCK / MODIFY / DELAY 重叠 glob 在注册阶段 fail-fast，禁止后注册句柄静默接管；
 * MONITOR 只读，支持多个句柄并存并按注册顺序全部观测最终帧。句柄 close 只从规则表逻辑移除，不 unroute、
 * 不影响 HTTP；运行时保留唯一原生 handler 复用，不随清空规则重复注册。</p>
 *
 * <p>实现上使用包内 {@link WebSocketRoute} 虚拟端点把现有能力句柄串成同向双向管线：
 * 每个阶段的 page 输出与 server 输出分别交叉接到下一阶段的 server 入口与 page 入口，
 * 使两个方向都按固定优先级前进。</p>
 */
public final class WebSocketRouteRuntime {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketRouteRuntime.class);
    private static final Pattern CATCH_ALL = Pattern.compile(".*");
    private static final Object LOCK = new Object();
    private static final Map<Object, WebSocketRouteRuntime> RUNTIMES = new IdentityHashMap<>();

    private final List<RuleEntry> rules = new ArrayList<>();
    private long sequence;
    private volatile boolean contextClosed;

    private WebSocketRouteRuntime() {
    }

    /** 取得（必要时创建并注册唯一原生 handler）指定 context 的运行时。 */
    static WebSocketRouteRuntime forContext(Object context) {
        Objects.requireNonNull(context, "context");
        synchronized (LOCK) {
            WebSocketRouteRuntime existing = RUNTIMES.get(context);
            if (existing != null) {
                return existing;
            }
            WebSocketRouteRuntime runtime = new WebSocketRouteRuntime();
            runtime.registerNativeHandler(context);
            RUNTIMES.put(context, runtime);
            runtime.attachContextCloseHook(context);
            return runtime;
        }
    }

    /**
     * 直接调用 {@code context.close()}（不经过框架 lifecycle）时也回收静态表与各类句柄注册表，
     * 避免 runtime / handle / evidence 继续强引用已关闭 Context。
     */
    private void attachContextCloseHook(Object context) {
        if (!(context instanceof BrowserContext browserContext)) {
            return;
        }
        try {
            browserContext.onClose(closed -> {
                WebSocketContextGuard.markClosed(closed);
                WebSocketMockHandleRegistry.clearContext(closed);
                WebSocketMonitorHandleRegistry.clearContext(closed);
                WebSocketModifyHandleRegistry.clearContext(closed);
                WebSocketDelayHandleRegistry.clearContext(closed);
                clearContext(closed);
                WebSocketEvidenceRegistry.clearContext(closed);
            });
        } catch (Throwable t) {
            LOGGER.debug("[WebSocketRoute] context close hook registration ignored: {}", sanitize(t.toString()));
        }
    }

    /** 注册一条规则；匹配器由框架层统一编译（路径 glob 不要求用户写 {@code **}），同能力重叠 fail-fast。 */
    void register(WebSocketRouteHandle handle, WebSocketUrlMatcher matcher) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(matcher, "matcher");
        String globKey = matcher.key();
        Kind kind = kindOf(handle);
        synchronized (this) {
            if (contextClosed) {
                throw new IllegalStateException("WebSocket route registration rejected: BrowserContext is closing or closed");
            }
            purgeInactiveLocked();
            if (kind == Kind.MOCK || kind == Kind.MODIFY || kind == Kind.DELAY) {
                for (RuleEntry entry : rules) {
                    if (entry.kind == kind && entry.handle.isActive()
                            && entry.matcher.overlaps(matcher)) {
                        throw new WebSocketRouteConflictException(
                                "overlapping WebSocket " + kind.name().toLowerCase(Locale.ROOT)
                                        + " glob: new=" + sanitize(globKey)
                                        + ", existing=" + sanitize(entry.globKey));
                    }
                }
            }
            rules.add(new RuleEntry(handle, globKey, kind, sequence++, matcher));
        }
    }

    /** 句柄关闭时从规则表摘除（幂等；运行时本身保留以复用唯一原生 handler）。 */
    static void unregister(WebSocketRouteHandle handle) {
        if (handle == null) {
            return;
        }
        synchronized (LOCK) {
            for (WebSocketRouteRuntime runtime : RUNTIMES.values()) {
                runtime.unregisterLocal(handle);
            }
        }
    }

    /** Context 关闭路径：清理并忘记运行时，避免静态表持有已关闭 context。 */
    public static void clearContext(Object context) {
        if (context == null) {
            return;
        }
        WebSocketRouteRuntime removed;
        synchronized (LOCK) {
            removed = RUNTIMES.remove(context);
        }
        if (removed != null) {
            removed.closeLocal();
        }
    }

    private void registerNativeHandler(Object context) {
        GuardedDriverCall guard = GuardedDriverCallRegistry.channelFor((BrowserContext) context);
        guard.routeWebSocket(context, CATCH_ALL, this::onRoute);
    }

    private synchronized void unregisterLocal(WebSocketRouteHandle handle) {
        rules.removeIf(entry -> entry.handle == handle);
    }

    private synchronized void closeLocal() {
        contextClosed = true;
        rules.clear();
    }

    private synchronized void purgeInactiveLocked() {
        rules.removeIf(entry -> !entry.handle.isActive());
    }

    private void onRoute(Object nativeRoute) {
        if (nativeRoute == null) {
            return;
        }
        List<RuleEntry> snapshot;
        synchronized (this) {
            if (contextClosed) {
                return;
            }
            purgeInactiveLocked();
            snapshot = new ArrayList<>(rules);
        }
        ConnectionSession session = null;
        try {
            session = new ConnectionSession(nativeRoute, snapshot);
            session.start();
        } catch (Throwable t) {
            LOGGER.debug("[WebSocketRoute] dispatcher connection setup failed: {}",
                    SensitiveDataSanitizer.sanitizeLine(t.toString()));
            if (session == null || !session.nativeConnectAttempted()) {
                try {
                    new ConnectionSession(nativeRoute, List.of()).start();
                } catch (Throwable fallbackFailure) {
                    LOGGER.debug("[WebSocketRoute] dispatcher passthrough fallback failed: {}",
                            SensitiveDataSanitizer.sanitizeLine(fallbackFailure.toString()));
                }
            }
        }
    }

    private static Kind kindOf(WebSocketRouteHandle handle) {
        if (handle instanceof WebSocketMockHandle) {
            return Kind.MOCK;
        }
        if (handle instanceof WebSocketModifyHandle) {
            return Kind.MODIFY;
        }
        if (handle instanceof WebSocketDelayHandle) {
            return Kind.DELAY;
        }
        if (handle instanceof WebSocketMonitorHandle) {
            return Kind.MONITOR;
        }
        throw new IllegalArgumentException("unsupported WebSocket handle: " + handle.getClass().getName());
    }

    private static String sanitize(String value) {
        return SensitiveDataSanitizer.sanitizeLine(value);
    }

    private enum Kind {
        MOCK, MODIFY, DELAY, MONITOR
    }

    private static final class RuleEntry {
        private final WebSocketRouteHandle handle;
        private final String globKey;
        private final Kind kind;
        private final long seq;
        private final WebSocketUrlMatcher matcher;

        private RuleEntry(WebSocketRouteHandle handle, String globKey, Kind kind, long seq,
                          WebSocketUrlMatcher matcher) {
            this.handle = handle;
            this.globKey = globKey;
            this.kind = kind;
            this.seq = seq;
            this.matcher = matcher;
        }
    }

    /**
     * 单条 WebSocket 连接的管线会话。
     *
     * <p>固定能力优先级：{@code MOCK > MODIFY > DELAY > MONITOR}。连接层 MOCK 位于最上游；
     * 帧阶段顺序固定为 {@code MODIFY -> DELAY -> MONITOR -> 出口}，两个方向一致。
     * 同能力（MOCK/MODIFY/DELAY）重叠已在注册阶段 fail-fast；MONITOR 可按注册顺序多个并存。</p>
     */
    private final class ConnectionSession {

        private final Object nativePage;
        private final String url;
        private final List<String> protocols;
        private final List<AbstractWebSocketPassThroughHandle> stages = new ArrayList<>();
        private WebSocketMockHandle mock;
        private Object nativeServer;
        private volatile Object nativeMockServer;
        private Endpoint upstream;
        private Endpoint pageInput;
        private Endpoint pageOutput;
        private Endpoint serverInput;
        private Endpoint mockRoute;
        private volatile Endpoint mockServerRoute;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private boolean nativeConnectAttempted;
        private final List<WebSocketFrame> bufferedMockServerFrames = new ArrayList<>();

        private ConnectionSession(Object nativePage, List<RuleEntry> rules) {
            this.nativePage = nativePage;
            this.url = WebSocketNativeSupport.url(nativePage);
            List<String> values = WebSocketNativeSupport.protocols(nativePage);
            this.protocols = values.isEmpty() ? List.of() : List.copyOf(values);
            select(rules);
        }

        private void select(List<RuleEntry> rules) {
            RuleEntry modify = null;
            RuleEntry delay = null;
            List<RuleEntry> monitors = new ArrayList<>();
            for (RuleEntry entry : rules) {
                if (!entry.handle.isActive() || !entry.matcher.matches(url)) {
                    continue;
                }
                switch (entry.kind) {
                    case MOCK -> {
                        if (mock == null || entry.seq > mockSequence) {
                            mockSequence = entry.seq;
                            mock = (WebSocketMockHandle) entry.handle;
                        }
                    }
                    case MODIFY -> {
                        if (modify == null || entry.seq > modify.seq) {
                            modify = entry;
                        }
                    }
                    case DELAY -> {
                        if (delay == null || entry.seq > delay.seq) {
                            delay = entry;
                        }
                    }
                    case MONITOR -> monitors.add(entry);
                }
            }
            if (modify != null) {
                stages.add((AbstractWebSocketPassThroughHandle) modify.handle);
            }
            if (delay != null) {
                stages.add((AbstractWebSocketPassThroughHandle) delay.handle);
            }
            monitors.sort(Comparator.comparingLong(entry -> entry.seq));
            for (RuleEntry entry : monitors) {
                stages.add((AbstractWebSocketPassThroughHandle) entry.handle);
            }
        }

        private long mockSequence = Long.MIN_VALUE;

        private void start() {
            if (mock == null && stages.isEmpty()) {
                transparentPassThrough();
                return;
            }
            buildMockEndpointsIfNeeded();
            if (stages.isEmpty()) {
                WebSocketNativeSupport.onMessage(nativePage, this::deliverPageToMock);
                WebSocketNativeSupport.onClose(nativePage, this::onNativePageClose);
                mock.onRoute(mockRoute);
                return;
            }
            int count = stages.size();
            List<Endpoint> pageInputs = new ArrayList<>(count);
            List<Endpoint> serverOutputs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                pageInputs.add(new Endpoint(url, protocols));
                serverOutputs.add(new Endpoint(url, protocols));
            }
            pageInput = pageInputs.get(0);
            pageOutput = pageInputs.get(count - 1);
            serverInput = serverOutputs.get(0);
            pageOutput.textSender = text -> WebSocketNativeSupport.sendText(nativePage, text);
            pageOutput.binarySender = bytes -> WebSocketNativeSupport.sendBinary(nativePage, bytes);
            pageOutput.closeAction = (code, reason) -> closeNative(nativePage,
                    code == null ? 1000 : code, reason == null ? "" : reason);
            for (int i = 0; i < count; i++) {
                final int stageIndex = i;
                pageInputs.get(i).connectSupplier = () -> serverOutputs.get(stageIndex);
            }
            for (int i = 0; i + 1 < count; i++) {
                // 双向都按同一优先级顺序前行：stage[i] 的 page 入口输出喂给 stage[i+1] 的 server 入口，
                // stage[i] 的 server 输出喂给 stage[i+1] 的 page 入口；关闭信号同理。
                linkForward(serverOutputs.get(i), pageInputs.get(i + 1));
                linkForward(pageInputs.get(i), serverOutputs.get(i + 1));
            }
            Endpoint last = serverOutputs.get(count - 1);
            if (mock != null) {
                wireMockUpstream(last);
            } else {
                wireRealUpstream(last);
            }
            for (int i = 0; i < count; i++) {
                stages.get(i).onRoute(pageInputs.get(i));
            }
            WebSocketNativeSupport.onMessage(nativePage, frame -> pageInput.deliverFrame(frame));
            WebSocketNativeSupport.onClose(nativePage, this::onNativePageClose);
            if (mock != null) {
                mock.onRoute(mockRoute);
            } else {
                connectRealUpstream();
            }
        }

        private void linkForward(Endpoint source, Endpoint target) {
            source.textSender = target::deliverText;
            source.binarySender = target::deliverBinary;
            source.closeAction = (code, reason) -> target.deliverClose(
                    code == null ? 1000 : code, reason == null ? "" : reason);
        }

        private void wireRealUpstream(Endpoint last) {
            upstream = last;
            last.textSender = text -> sendToNativeServer(text, null);
            last.binarySender = bytes -> sendToNativeServer(null, bytes);
            last.closeAction = (code, reason) -> closeNative(nativeServer,
                    code == null ? 1000 : code, reason == null ? "" : reason);
            last.connectSupplier = () -> last;
        }

        private void wireMockUpstream(Endpoint last) {
            upstream = last;
            last.textSender = text -> deliverPageToMock(new TextFrame(text));
            last.binarySender = bytes -> deliverPageToMock(new BinaryFrame(bytes));
            last.closeAction = (code, reason) -> onMockUpstreamClosed();
            last.connectSupplier = () -> last;
        }

        private void buildMockEndpointsIfNeeded() {
            if (mock == null) {
                return;
            }
            mockRoute = new Endpoint(url, protocols);
            mockRoute.textSender = text -> deliverMockToPage(new TextFrame(text));
            mockRoute.binarySender = bytes -> deliverMockToPage(new BinaryFrame(bytes));
            mockRoute.closeAction = (code, reason) -> closeNative(nativePage,
                    code == null ? 1000 : code, reason == null ? "" : reason);
            mockRoute.connectSupplier = this::ensureMockServer;
        }

        private boolean nativeConnectAttempted() {
            return nativeConnectAttempted;
        }

        private WebSocketRoute ensureMockServer() {
            synchronized (this) {
                if (nativeMockServer != null) {
                    return mockServerRoute;
                }
                nativeConnectAttempted = true;
                Object connectedServer;
                try {
                    connectedServer = WebSocketNativeSupport.connectToServer(nativePage);
                } catch (Throwable t) {
                    LOGGER.debug("[WebSocketRoute] mock connectToServer failed: {}",
                            SensitiveDataSanitizer.sanitizeLine(t.toString()));
                    connectedServer = null;
                }
                if (connectedServer == null) {
                    // 上游连接失败时不能返回一个带页面元数据的虚拟 server route，否则 MockHandle
                    // 会误认为 connectToServer 成功并跳过 fail-open。
                    return null;
                }
                // 建连成功后立即一次性物化上游连接元数据，再发布虚拟 server route 并挂接原生监听，
                // 避免后续回调/快照看到挂接前的页面请求元数据（快照时序一致）。
                WebSocketConnectionView upstreamConnection;
                try {
                    upstreamConnection = WebSocketNativeSupport.connectionView(connectedServer);
                } catch (Throwable t) {
                    LOGGER.trace("[WebSocketRoute] mock server connection view unavailable: {}", t.toString());
                    upstreamConnection = new WebSocketConnectionView(url, protocols);
                }
                nativeMockServer = connectedServer;
                Endpoint endpoint = new Endpoint(upstreamConnection.url(), upstreamConnection.protocols());
                endpoint.textSender = text -> sendToNativeMockServer(text, null);
                endpoint.binarySender = bytes -> sendToNativeMockServer(null, bytes);
                endpoint.closeAction = (code, reason) -> closeNative(nativeMockServer,
                        code == null ? 1000 : code, reason == null ? "" : reason);
                endpoint.onMessageAttached(this::flushBufferedMockServerFrames);
                mockServerRoute = endpoint;
                WebSocketNativeSupport.onMessage(connectedServer, this::onNativeMockServerMessage);
                WebSocketNativeSupport.onClose(connectedServer, this::onNativeServerClose);
                return endpoint;
            }
        }

        private void onNativeMockServerMessage(WebSocketFrame frame) {
            Endpoint route = mockServerRoute;
            WebSocketMockHandle mockHandle = mock;
            boolean deliverToRoute;
            synchronized (this) {
                deliverToRoute = route != null && route.hasMessageListener();
                if (!deliverToRoute && mockHandle != null && mockHandle.hasHandler()) {
                    bufferedMockServerFrames.add(frame);
                    return;
                }
            }
            if (deliverToRoute) {
                route.deliverFrame(frame);
            } else {
                deliverMockToPage(frame);
            }
        }

        private void flushBufferedMockServerFrames() {
            List<WebSocketFrame> pending;
            synchronized (this) {
                if (bufferedMockServerFrames.isEmpty()) {
                    return;
                }
                pending = new ArrayList<>(bufferedMockServerFrames);
                bufferedMockServerFrames.clear();
            }
            Endpoint route = mockServerRoute;
            for (WebSocketFrame frame : pending) {
                if (route != null && route.hasMessageListener()) {
                    route.deliverFrame(frame);
                } else {
                    deliverMockToPage(frame);
                }
            }
        }

        private void connectRealUpstream() {
            nativeConnectAttempted = true;
            try {
                nativeServer = WebSocketNativeSupport.connectToServer(nativePage);
            } catch (Throwable t) {
                LOGGER.debug("[WebSocketRoute] real upstream connect failed: {}",
                        SensitiveDataSanitizer.sanitizeLine(t.toString()));
                nativeServer = null;
            }
            if (nativeServer == null) {
                return;
            }
            try {
                upstream.url = WebSocketNativeSupport.url(nativeServer);
                upstream.protocols = WebSocketNativeSupport.protocols(nativeServer);
            } catch (Throwable t) {
                LOGGER.trace("[WebSocketRoute] server connection view unavailable: {}", t.toString());
            }
            WebSocketNativeSupport.onMessage(nativeServer, frame -> {
                if (serverInput != null) {
                    serverInput.deliverFrame(frame);
                }
            });
            WebSocketNativeSupport.onClose(nativeServer, (code, reason) -> {
                if (serverInput != null) {
                    serverInput.deliverClose(code == null ? 1000 : code, reason == null ? "" : reason);
                }
            });
        }

        private void transparentPassThrough() {
            try {
                Object server = WebSocketNativeSupport.connectToServer(nativePage);
                if (server == null) {
                    return;
                }
                WebSocketNativeSupport.onMessage(nativePage, frame -> forwardNative(server, frame));
                WebSocketNativeSupport.onMessage(server, frame -> forwardNative(nativePage, frame));
                WebSocketNativeSupport.onClose(nativePage,
                        (code, reason) -> closeNative(server, code == null ? 1000 : code,
                                reason == null ? "" : reason));
                WebSocketNativeSupport.onClose(server,
                        (code, reason) -> closeNative(nativePage, code == null ? 1000 : code,
                                reason == null ? "" : reason));
            } catch (Throwable t) {
                LOGGER.debug("[WebSocketRoute] passthrough connectToServer failed: {}",
                        SensitiveDataSanitizer.sanitizeLine(t.toString()));
            }
        }

        private void deliverPageToMock(WebSocketFrame frame) {
            if (mockRoute != null && mockRoute.hasMessageListener()) {
                mockRoute.deliverFrame(frame);
                return;
            }
            if (nativeMockServer != null) {
                forwardNative(nativeMockServer, frame);
            }
        }

        private void deliverMockToPage(WebSocketFrame frame) {
            if (stages.isEmpty()) {
                forwardNative(nativePage, frame);
                return;
            }
            if (serverInput != null) {
                serverInput.deliverFrame(frame);
            }
        }

        private void onNativePageClose(Integer code, String reason) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            int closeCode = code == null ? 0 : code;
            String closeReason = reason == null ? "" : reason;
            boolean deliveredToMock = false;
            if (mock != null && mockRoute != null && mockRoute.hasCloseHandler()) {
                deliveredToMock = true;
                mockRoute.deliverClose(closeCode, reason);
            }
            if (!stages.isEmpty() && pageInput != null) {
                pageInput.deliverClose(closeCode, closeReason);
            } else if (mock != null && (!deliveredToMock || mock.isActive())) {
                closeNative(nativeMockServer, closeCode, closeReason);
            }
        }

        private void onNativeServerClose(Integer code, String reason) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            int closeCode = code == null ? 0 : code;
            String closeReason = reason == null ? "" : reason;
            if (mock != null && mock.isActive() && mockRoute != null && mockRoute.hasCloseHandler()) {
                mockRoute.deliverClose(closeCode, reason);
            }
            if (!stages.isEmpty() && serverInput != null) {
                serverInput.deliverClose(closeCode, closeReason);
            } else if (mock != null) {
                closeNative(nativePage, closeCode, closeReason);
            }
        }

        private void onMockUpstreamClosed() {
            closeNative(nativeMockServer, 1000, "");
        }

        private void sendToNativeServer(String text, byte[] binary) {
            if (nativeServer == null) {
                throw new IllegalStateException("connectToServer unavailable");
            }
            forwardNative(nativeServer, text != null ? new TextFrame(text) : new BinaryFrame(binary));
        }

        private void sendToNativeMockServer(String text, byte[] binary) {
            if (nativeMockServer == null) {
                throw new IllegalStateException("mock server route unavailable");
            }
            forwardNative(nativeMockServer, text != null ? new TextFrame(text) : new BinaryFrame(binary));
        }

        private void closeNative(Object route, int code, String reason) {
            if (route == null) {
                return;
            }
            try {
                WebSocketNativeSupport.close(route, code, reason);
            } catch (Throwable t) {
                LOGGER.trace("[WebSocketRoute] close ignored: {}", t.toString());
            }
        }

        private void forwardNative(Object route, WebSocketFrame frame) {
            try {
                byte[] binary = frame.binary();
                if (binary != null) {
                    WebSocketNativeSupport.sendBinary(route, binary);
                } else {
                    WebSocketNativeSupport.sendText(route, frame.text() == null ? "" : frame.text());
                }
            } catch (Throwable t) {
                throw new IllegalStateException("native WebSocket send failed", t);
            }
        }
    }

    /** 虚拟端点：把既有句柄对 WebSocketRoute 的调用桥接到当前连接阶段。 */
    private static final class Endpoint implements WebSocketRoute {

        private volatile String url;
        private volatile List<String> protocols;
        private volatile Consumer<String> textSender;
        private volatile Consumer<byte[]> binarySender;
        private volatile BiConsumer<Integer, String> closeAction;
        private volatile Supplier<WebSocketRoute> connectSupplier;
        private volatile Consumer<WebSocketFrame> messageListener;
        private volatile BiConsumer<Integer, String> closeHandler;
        private volatile Runnable onMessageAttached;

        private Endpoint(String url, List<String> protocols) {
            this.url = url;
            this.protocols = protocols == null ? List.of() : List.copyOf(protocols);
        }

        void onMessageAttached(Runnable callback) {
            this.onMessageAttached = callback;
        }

        void deliverFrame(WebSocketFrame frame) {
            Consumer<WebSocketFrame> listener = messageListener;
            if (listener != null) {
                listener.accept(frame);
            }
        }

        void deliverText(String text) {
            deliverFrame(new TextFrame(text));
        }

        void deliverBinary(byte[] bytes) {
            deliverFrame(new BinaryFrame(bytes));
        }

        void deliverClose(int code, String reason) {
            BiConsumer<Integer, String> listener = closeHandler;
            if (listener != null) {
                listener.accept(code, reason);
            }
        }

        private boolean hasMessageListener() {
            return messageListener != null;
        }

        private boolean hasCloseHandler() {
            return closeHandler != null;
        }

        @Override
        public String url() {
            return url;
        }

        @Override
        public List<String> protocols() {
            return protocols;
        }

        @Override
        public void onMessage(Consumer<WebSocketFrame> handler) {
            this.messageListener = handler;
            Runnable callback = onMessageAttached;
            onMessageAttached = null;
            if (callback != null) {
                callback.run();
            }
        }

        @Override
        public void onClose(BiConsumer<Integer, String> handler) {
            this.closeHandler = handler;
        }

        @Override
        public void send(String message) {
            Consumer<String> sender = textSender;
            if (sender != null) {
                sender.accept(message);
            }
        }

        @Override
        public void send(byte[] message) {
            Consumer<byte[]> sender = binarySender;
            if (sender != null) {
                sender.accept(message);
            }
        }

        @Override
        public void close(CloseOptions options) {
            BiConsumer<Integer, String> action = closeAction;
            if (action != null) {
                int code = options == null || options.code == null ? 1000 : options.code;
                String reason = options == null || options.reason == null ? "" : options.reason;
                action.accept(code, reason);
            }
        }

        @Override
        public WebSocketRoute connectToServer() {
            Supplier<WebSocketRoute> supplier = connectSupplier;
            return supplier == null ? null : supplier.get();
        }
    }

    private static final class TextFrame implements WebSocketFrame {
        private final String text;

        private TextFrame(String text) {
            this.text = text;
        }

        @Override
        public byte[] binary() {
            return null;
        }

        @Override
        public String text() {
            return text;
        }
    }

    private static final class BinaryFrame implements WebSocketFrame {
        private final byte[] bytes;

        private BinaryFrame(byte[] bytes) {
            this.bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public byte[] binary() {
            return bytes.clone();
        }

        @Override
        public String text() {
            return null;
        }
    }
}