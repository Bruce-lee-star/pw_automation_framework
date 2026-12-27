package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 按 {@code BrowserContext} 管理框架持有的 WebSocket mock 句柄。
 *
 * <p>Playwright 1.65 没有"按单条 routeWebSocket 注销"的驱动 API，因此这里只做<b>框架层逻辑注销</b>：
 * 关闭句柄 → 置 {@code active=false} → 摘除注册表 → 释放原生 route 强引用。
 * <b>绝不调用 {@code unrouteAll()}</b>，也绝不触碰 HTTP route 规则。</p>
 */
public final class WebSocketMockHandleRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketMockHandleRegistry.class);
    private static final Object LOCK = new Object();
    /** 以 context 对象身份为键，避免不同连接因 equals 实现意外合并。 */
    private static final IdentityHashMap<Object, Set<WebSocketMockHandle>> HANDLES = new IdentityHashMap<>();

    private WebSocketMockHandleRegistry() {
    }

    /** 登记句柄（由 DSL 在注册成功后调用）；同 context 重叠 glob 会记录冲突告警。 */
    public static void register(Object context, WebSocketMockHandle handle) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(handle, "handle");
        String warning = null;
        synchronized (LOCK) {
            Set<WebSocketMockHandle> existing = HANDLES.computeIfAbsent(
                    context, key -> Collections.newSetFromMap(new IdentityHashMap<>()));
            for (WebSocketMockHandle other : existing) {
                if (patternsOverlap(handle.globKey(), other.globKey())) {
                    warning = "[WebSocketRoute] overlapping WebSocket mock glob on same context: new="
                            + handle.globDisplay() + ", existing=" + other.globDisplay();
                    break;
                }
            }
            existing.add(handle);
        }
        if (warning != null) {
            LOGGER.warn(warning);
        }
    }

    /**
     * 标记 Context 已进入关闭清理；后续 WebSocket 注册会被拒绝，防止关闭后登记“幽灵规则”。
     * 仅 {@code WebSocketLifecycleImpl.clearContext}（Context 关闭路径）调用；规则清空不标记。
     */
    public static void markContextClosed(Object context) {
        WebSocketContextGuard.markClosed(context);
    }

    /** 单个句柄关闭时摘除自身（幂等）。 */
    public static void remove(Object context, WebSocketMockHandle handle) {
        if (context == null || handle == null) {
            return;
        }
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.get(context);
            if (handles != null) {
                handles.remove(handle);
                if (handles.isEmpty()) {
                    HANDLES.remove(context);
                }
            }
        }
    }

    /**
     * 幂等清理指定 context 的全部 WebSocket mock 句柄（仅逻辑注销，不 unroute）。
     *
     * @return 本次实际关闭的句柄数（重复调用返回 0）
     */
    public static int clearContext(Object context) {
        if (context == null) {
            return 0;
        }
        Set<WebSocketMockHandle> snapshot;
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.remove(context);
            if (handles == null || handles.isEmpty()) {
                return 0;
            }
            snapshot = Set.copyOf(handles);
        }
        int closed = 0;
        for (WebSocketMockHandle handle : snapshot) {
            try {
                handle.close();
                closed++;
            } catch (RuntimeException e) {
                LOGGER.debug("[WebSocketRoute] handle close during clearContext failed: {}", e.toString());
            }
        }
        return closed;
    }

    /**
     * 幂等清理全部 context 的 WebSocket mock 句柄（仅逻辑注销，不 unroute）。
     *
     * @return 本次实际关闭的句柄数（重复调用返回 0）
     */
    public static int clearAll() {
        List<WebSocketMockHandle> snapshot = new ArrayList<>();
        synchronized (LOCK) {
            for (Set<WebSocketMockHandle> handles : HANDLES.values()) {
                if (handles != null) {
                    snapshot.addAll(handles);
                }
            }
            HANDLES.clear();
        }
        int closed = 0;
        for (WebSocketMockHandle handle : snapshot) {
            try {
                handle.close();
                closed++;
            } catch (RuntimeException e) {
                LOGGER.debug("[WebSocketRoute] handle close during clearAll failed: {}", e.toString());
            }
        }
        return closed;
    }

    /**
     * 诊断指定 context 当前登记的 WebSocket mock glob 冲突（重复或宽泛通配覆盖）。
     *
     * @return 脱敏后的冲突描述快照；无冲突返回空列表
     */
    public static List<String> diagnoseConflicts(Object context) {
        if (context == null) {
            return List.of();
        }
        List<WebSocketMockHandle> snapshot;
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.get(context);
            snapshot = handles == null ? List.of() : new ArrayList<>(handles);
        }
        List<String> conflicts = new ArrayList<>();
        for (int i = 0; i < snapshot.size(); i++) {
            WebSocketMockHandle left = snapshot.get(i);
            for (int j = i + 1; j < snapshot.size(); j++) {
                WebSocketMockHandle right = snapshot.get(j);
                if (patternsOverlap(left.globKey(), right.globKey())) {
                    conflicts.add("overlapping WebSocket mock globs: " + left.globDisplay()
                            + (left.globKey().equals(right.globKey()) ? " / duplicate " : " / ")
                            + right.globDisplay());
                }
            }
        }
        return List.copyOf(conflicts);
    }

    /**
     * glob 重叠判定：先做相同/{@code **}/前缀的保守快速判断，再委托
     * {@link WebSocketUrlMatcher#overlaps(WebSocketUrlMatcher)} 处理路径归一化、单星号、
     * 花括号、路径与完整 URL 交叉等形式；无法编译的旧式 Pattern 文本退化为仅保守判断。
     */
    static boolean patternsOverlap(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        if (left.equals(right)) {
            return true;
        }
        if ("**".equals(left) || "**".equals(right)) {
            return true;
        }
        String leftPrefix = left.endsWith("**") ? left.substring(0, left.length() - 2) : null;
        String rightPrefix = right.endsWith("**") ? right.substring(0, right.length() - 2) : null;
        if (leftPrefix != null && !leftPrefix.isEmpty() && right.startsWith(leftPrefix)) {
            return true;
        }
        if (rightPrefix != null && !rightPrefix.isEmpty() && left.startsWith(rightPrefix)) {
            return true;
        }
        try {
            return WebSocketUrlMatcher.compile(left).overlaps(WebSocketUrlMatcher.compile(right));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 仅供测试观察：指定 context 当前登记的句柄数。 */
    public static int sizeForTest(Object context) {
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.get(context);
            return handles == null ? 0 : handles.size();
        }
    }
}
