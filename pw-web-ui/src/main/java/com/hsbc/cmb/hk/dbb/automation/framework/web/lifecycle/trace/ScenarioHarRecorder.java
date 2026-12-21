package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.ContextOutcomeBinding;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.BrowserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Scenario 级 HAR 录制收口（Playwright 1.65 {@code NewContextOptions.setRecordHarPath}）。
 *
 * <h2>为什么在 context.close() 之后</h2>
 * <p>{@code setRecordHarPath} 产出的 HAR 在 {@link BrowserContext#close()} 时<b>才完整落盘</b>；
 * 因此本类<b>只能</b>在 {@code closeContext()} 内 {@code context.close()} 返回之后调用
 * （与视频 {@code Video.path()} 同族时机）。
 *
 * <h2>数据流（高危数据面）</h2>
 * <pre>
 *   createContext → 解析 harTarget → setRecordHarPath(raw)
 *   context.close() → HAR 原始文件落盘
 *   onContextClosing → 有界等待落盘 → 读 JSON → 递归脱敏 → 写 sanitized 文件
 *                    → ReportingBridge.attachHar(outcomeId, sanitized) → 删除 raw → retention
 * </pre>
 * 原始 HAR 绝不直接挂报告；即使 {@code content=OMIT}，请求头 / Cookie / query 仍可能带凭据。
 *
 * <h2>归属与健壮性</h2>
 * <ul>
 *   <li>context → outcomeId 绑定来自 {@link ContextOutcomeBinding}，收尾线程<b>不取</b>"最近活动用例"；</li>
 *   <li>context → HAR 路径 / scenario 窗口按 context 绑定（弱键，避免泄漏），并发互不串扰；</li>
 *   <li>等待有界、JSON 解析 / 脱敏 / 挂载任何失败只 debug/warn 并删除原始文件，
 *       <b>不影响 context.close() 或用例结果</b>。</li>
 * </ul>
 *
 * @apiNote framework-internal：由框架生命周期调用，业务代码不得依赖。
 */
public final class ScenarioHarRecorder {

    private static final Logger logger = LoggerFactory.getLogger(ScenarioHarRecorder.class);

    /** context → 本次 HAR 会话（弱键：Context 未覆写 equals/hashCode，按身份匹配且可 GC 回收）。 */
    private static final Map<BrowserContext, HarSession> SESSIONS =
            Collections.synchronizedMap(new WeakHashMap<>());

    //  线程级（与 ScenarioTraceRecorder 同口径）：Cucumber @After 会清用例级 TestContextHolder，
    //    而窗口/用例标识在场景收尾主线程与 context 创建线程之间需要可靠传递。
    private static final ThreadLocal<String> SCENARIO_ID = new ThreadLocal<>();
    private static final ThreadLocal<Long> WINDOW_START_MS = new ThreadLocal<>();

    /** 落盘确认轮询间隔（毫秒）。 */
    private static final long POLL_INTERVAL_MS = 50L;

    private ScenarioHarRecorder() {
    }

    /** 是否在本次会话中启用了 HAR（门面读配置，无 Playwright 类型）。 */
    public static boolean isEnabled() {
        return HarRecordingConfig.isEnabled();
    }

    /** 当前线程记录到的 scenarioId（供文件名使用；未开始场景时返回 null）。 */
    public static String currentScenarioId() {
        return SCENARIO_ID.get();
    }

    /**
     * 当前线程解析 HAR 原始落点：优先报告按 outcomeId 指定，再报告当前句柄，最后配置目录。
     * 报告旁路失败一律降级，不影响 Context 创建。
     */
    public static Path resolveHarTargetForCurrentContext(String fallbackName) {
        try {
            String id = ReportingBridgeRegistry.get().currentOutcomeId();
            if (id != null && !id.isBlank()) {
                Path byId = ReportingBridgeRegistry.get().harTargetByOutcomeId(id);
                if (byId != null) {
                    return byId;
                }
            }
            Path target = ReportingBridgeRegistry.get().harTarget();
            if (target != null) {
                return target;
            }
        } catch (Exception ignore) {
            logger.debug("[har] target resolution failed; falling back to configured dir", ignore);
        }
        return Paths.get(HarRecordingConfig.directory(), fallbackName);
    }

    /**
     * context 绑定版落点解析（供测试与异步收尾核对）：有绑定 outcomeId 时<b>只</b>用该 id 解析，
     * 缺失则回落配置目录，绝不借"最近活动用例"的 per-case 目录。
     */
    static Path resolveHarTarget(BrowserContext context, String fallbackName) {
        try {
            String id = context != null ? ContextOutcomeBinding.outcomeId(context) : null;
            if (id != null) {
                Path byId = ReportingBridgeRegistry.get().harTargetByOutcomeId(id);
                if (byId != null) {
                    return byId;
                }
                return Paths.get(HarRecordingConfig.directory(), fallbackName);
            }
            Path target = ReportingBridgeRegistry.get().harTarget();
            if (target != null) {
                return target;
            }
        } catch (Exception ignore) {
            logger.debug("[har] context-bound target resolution failed; falling back", ignore);
        }
        return Paths.get(HarRecordingConfig.directory(), fallbackName);
    }

    /**
     * context 创建后登记 HAR 原始落点（{@code null} = 未启用 / 解析失败，安全跳过）。
     */
    public static void onContextCreated(Object context, Path harPath) {
        if (context == null || harPath == null) {
            return;
        }
        BrowserContext browserContext;
        try {
            browserContext = requireBrowserContext(context);
        } catch (RuntimeException e) {
            logger.warn("[har] context binding skipped: {}", e.getMessage());
            return;
        }
        HarSession session = new HarSession(harPath);
        session.scenarioId = SCENARIO_ID.get();
        session.startMs = WINDOW_START_MS.get();
        SESSIONS.put(browserContext, session);
        logger.debug("[har] context bound to {} (scenario={})", harPath, session.scenarioId);
    }

    /** scenario 开始：记录用例标识与窗口起点，并写入当前 context 的绑定会话。 */
    public static void onScenarioStart(String scenarioId) {
        SCENARIO_ID.set(scenarioId);
        WINDOW_START_MS.set(FrameworkClock.currentTimeMillis());
        HarSession session = sessionForCurrentContext();
        if (session != null) {
            session.scenarioId = scenarioId;
            session.startMs = WINDOW_START_MS.get();
        }
    }

    /** scenario 结束：记录窗口终点（HAR 导出仍在 close 后完成），清理线程级状态。 */
    public static void onScenarioEnd(String scenarioId, Boolean failed) {
        String id = scenarioId != null ? scenarioId : SCENARIO_ID.get();
        HarSession session = sessionForCurrentContext();
        if (session != null) {
            if (id != null) {
                session.scenarioId = id;
            }
            session.endMs = FrameworkClock.currentTimeMillis();
            session.outcome = failed == null ? "UNKNOWN" : (failed ? "FAIL" : "PASS");
        }
        SCENARIO_ID.remove();
        WINDOW_START_MS.remove();
    }

    /**
     * context 关闭<b>之后</b>调用：等待 HAR 落盘 → 脱敏 → 挂报告 → 删原始文件 → retention。
     *
     * <p>任何异常都只记日志；原始文件无论成功失败都删除（安全优先，绝不把未脱敏数据留在磁盘）。
     */
    public static void onContextClosing(Object context) {
        if (context == null) {
            return;
        }
        BrowserContext browserContext;
        try {
            browserContext = requireBrowserContext(context);
        } catch (RuntimeException e) {
            logger.warn("[har] post-close processing skipped: {}", e.getMessage());
            return;
        }
        HarSession session = SESSIONS.remove(browserContext);
        if (session == null) {
            return;
        }
        Path raw = session.rawPath;
        Path sanitizedPath = null;
        boolean mountSucceeded = false;
        // 归属严格来自 context 绑定，不用"最近活动用例"兜底；无绑定时桥返回 false 并清理暂存文件。
        String outcomeId = ContextOutcomeBinding.outcomeId(browserContext);
        try {
            if (!awaitLanding(raw)) {
                logger.warn("[har] raw file did not land within budget: {} (HAR skipped)", raw);
                return;
            }
            String sanitized = HarSanitizer.sanitizeJson(Files.readString(raw, StandardCharsets.UTF_8));
            sanitizedPath = sanitizedSibling(raw, session, outcomeId);
            Path parent = sanitizedPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(sanitizedPath, sanitized, StandardCharsets.UTF_8);

            boolean mounted = ReportingBridgeRegistry.get().attachHar(outcomeId, sanitizedPath);
            if (mounted) {
                mountSucceeded = true;
                logger.debug("[har] attached to report (outcomeId={}, scenario={}, file={}, windowMs={})",
                        outcomeId, session.scenarioId, sanitizedPath.getFileName(),
                        session.endMs == null || session.startMs == null
                                ? 0L : Math.max(0L, session.endMs - session.startMs));
            } else {
                logger.warn("[har] attach skipped: no active report outcome (outcomeId={})", outcomeId);
            }
        } catch (Exception e) {
            //  fail-open：JSON 坏 / 脱敏失败 / 报告桥不可用都不影响 context.close 与用例结果
            logger.warn("[har] post-close processing skipped: {}", e.getMessage());
        } finally {
            deleteQuietly(raw); // 原始 HAR 永不留存（含失败路径）
            if (!mountSucceeded) {
                //  报告挂载失败时脱敏副本不应成为无人认领的孤儿文件。
                deleteQuietly(sanitizedPath);
            }
            if (mountSucceeded) {
                try {
                    HarRetention.pruneIfDue(sanitizedPath);
                } catch (Exception ignore) {
                    logger.debug("[har] retention skipped: {}", ignore.getMessage());
                }
            }
        }
    }

    /** 有界等待 HAR 文件落盘：要求存在且大小连续两次稳定（>0），超时返回 false。 */
    private static boolean awaitLanding(Path raw) {
        long deadline = FrameworkClock.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(HarRecordingConfig.closeWaitTimeoutMs());
        long lastSize = -1L;
        int stableTicks = 0;
        while (FrameworkClock.nanoTime() < deadline) {
            try {
                if (Files.isRegularFile(raw)) {
                    long size = Files.size(raw);
                    if (size > 0 && size == lastSize && ++stableTicks >= 2) {
                        return true;
                    }
                    lastSize = size;
                    stableTicks = 0;
                }
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return Files.isRegularFile(raw);
            } catch (IOException e) {
                return false;
            }
        }
        try {
            return Files.isRegularFile(raw) && Files.size(raw) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** 脱敏文件与原始文件同目录；文件名带场景窗口与结果，让 HarSession 元数据真正落地。 */
    private static Path sanitizedSibling(Path raw, HarSession session, String outcomeId) {
        return raw.resolveSibling(HarRecordingConfig.sanitizedFileName(
                session.scenarioId, outcomeId, session.startMs, session.endMs, session.outcome));
    }

    private static void deleteQuietly(Path file) {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            logger.debug("[har] failed to delete raw file {}: {}", file, e.getMessage());
        }
    }

    /** 公开入口只收框架 Object；原生 BrowserContext 在本类内部一次转换，不进入公开签名。 */
    private static BrowserContext requireBrowserContext(Object context) {
        if (!(context instanceof BrowserContext browserContext)) {
            throw new IllegalArgumentException("HAR lifecycle context must be BrowserContext, got: "
                    + (context == null ? "null" : context.getClass().getName()));
        }
        return browserContext;
    }

    private static HarSession sessionForCurrentContext() {
        try {
            BrowserContext ctx = TestContextHolder.get().get(PlaywrightManager.CONTEXT_KEY);
            if (ctx == null) {
                ctx = PlaywrightManager.currentContextForThread();
            }
            return ctx == null ? null : SESSIONS.get(ctx);
        } catch (Exception e) {
            return null;
        }
    }

    /** 单 context 的 HAR 会话状态（可变字段由生命周期线程写入，收尾线程读取）。 */
    private static final class HarSession {
        final Path rawPath;
        volatile String scenarioId;
        volatile Long startMs;
        volatile Long endMs;
        volatile String outcome;

        HarSession(Path rawPath) {
            this.rawPath = rawPath;
        }
    }
}
