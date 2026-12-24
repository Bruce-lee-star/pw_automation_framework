package com.hsbc.cmb.hk.dbb.automation.framework.route.dispatch;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.route.RouteRuntime;
import com.hsbc.cmb.hk.dbb.automation.framework.route.claim.RouteClaim;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.ApiSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteCapability;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.modify.RequestBodyModifier;
import com.hsbc.cmb.hk.dbb.automation.framework.route.monitor.CapturedApiCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.util.ApiMatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.route.util.FieldReplacer;
import com.hsbc.cmb.hk.dbb.automation.framework.route.util.MediaType;
import com.microsoft.playwright.APIRequestContext;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 分发裁决器 —— 事件线程（Playwright 回调线程）的唯一入口，全程无阻塞。
 *
 * <p>执行契约（对齐 playwright-java-1.62.0 的 PendingHandler 机制）：
 * <ul>
 *   <li><b>事件线程绝不阻塞</b>：resume/fulfill 是异步命令（sendMessageAsync）；
 *       fetch/sleep 在调用线程（即 Playwright 事件线程）就地执行（sleep 经
 *       {@link RouteDelayScheduler} daemon 递归调度），不额外派发 IO 池，
 *       事件线程返回 pending（驱动返回 PendingHandler，请求挂起）；</li>
 *   <li><b>单所有权</b>：{@link RouteClaim} CAS 保证每个 Route 恰好一个终结者；</li>
 *   <li><b>转发状态保护</b>：MOCK intercept 的 {@code route.fetch()} 或 MODIFY/resume 一旦把业务请求
 *       真正发出，{@link RouteClaim#markIssued()} 置位；此后任何 {@code fallback()}（= 再次放行到真实网络）
 *       都被抑制（{@link com.hsbc.cmb.hk.dbb.automation.framework.route.dispatch.RouteAction#fallback
 *       RouteClaim, Route}），防异常路径（fulfill 失败 / sweep 超时兜底 / 运行时关闭）重复发业务请求
 *       （重复下单 / 重复副作用）；宁可 fail-closed（请求短暂悬挂）也绝不重复发送；</li>
 *   <li><b>匹配条件链式裁决</b>：规则匹配条件（method/resourceType/header/query/body…）不满足时
 *       {@code fallback}（驱动级 Fallback，不置 handled），Router 自动把请求交给下一个匹配
 *       pattern 的 handler；全部不满足时驱动自动 resume——请求永不悬挂；</li>
 *   <li><b>fail-open</b>：预算耗尽 / 队列满 / 规则退役 / 异常 → fallback 放行；</li>
 *   <li><b>额度</b>：延迟终结（DELAY / MOCK intercept）必须占 PendingGuard 额度，
 *       超限立即 fallback，防页面批量请求假死。</li>
 * </ul>
 */
public final class RouteDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(RouteDispatcher.class);

    /** DELAY 上限：单请求最多延迟毫秒数（防配置失误导致长悬挂）。 */
    private static final long MAX_DELAY_MS = 30_000L;

    /**
     * DELAY 到点交付模式（2026-10-11 定稿；2026-10-15 默认翻为 main 队列）。
     *
     * <p>true（<b>默认</b>）=<b>main 队列</b>：到点回调只入队（{@code RouteRuntime.enqueueMainAction}），
     * 由 main 业务线程 drain 执行 —— 协议调用 100% 收敛到 main（零并发写 Connection，消除调度线程
     * 与 main 竞争同一 Playwright 连接的窗口）。
     * <b>配套约束</b>：启用后业务 UI 等待必须改用 {@code RouteDsl.waitForUiFunction(...)}
     * （内部循环 drain + 短窗口 waitForFunction）——继续用原生 {@code page.waitForFunction} 会因
     * main 阻塞在等待中无人 drain 而挂死（E2E run-b 实证 15s 超时）。</p>
     *
     * <p>false（<b>opt-out</b>）=<b>直发</b>：仅用于"必须原生 {@code page.waitForFunction} 且接受
     * 理论并发窗口"的 UI 及时性关键场景。到点回调在调度线程直接 resume/fulfill（sendMessageAsync，
     * 不泵连接）；调度线程与 main 并发写 Connection 存在理论窗口，E2E 三连绿实证低概率，文档化接受
     * （fail-open 兜底），但不再作为默认。</p>
     */
    private static volatile boolean delayDeliveryMainQueue = true;

    /** 切换 DELAY 交付模式：true=main 队列（默认），false=直发 opt-out（仅 UI 及时性关键场景）。见 {@link #delayDeliveryMainQueue}。 */
    public static void setDelayDeliveryMainQueue(boolean enabled) {
        delayDeliveryMainQueue = enabled;
    }

    /** 当前 DELAY 交付模式是否 main 队列。 */
    public static boolean isDelayDeliveryMainQueue() {
        return delayDeliveryMainQueue;
    }

    /** T1 度量基线：进入分发器的请求数（= 路由层被触发的次数，即"下发次数"）。 */
    private final AtomicLong dispatchCount = new AtomicLong(0);
    /** T1 度量基线：真正命中规则条件并触发能力的请求数（<= 下发次数，即"路由命中数"）。 */
    private final AtomicLong hitCount = new AtomicLong(0);
    /**
     * DELAY 到点后<b>直接</b>在调度线程 resume / fulfill 的交付次数（P0-1 度量；对应 {@link #delayDeliveryMainQueue()} 默认 true 时的 opt-out false）。
     * 与 {@link #queuedDeliveries()} 之和 = DELAY 终结总数；两者比例反映"直发 vs main 队列"的实际占比。
     */
    private final AtomicLong directedDeliveries = new AtomicLong(0);
    /** DELAY 到点后只<b>入 main 队列</b>、由业务线程 drain 串行交付的次数（P0-1 度量；对应 {@link #delayDeliveryMainQueue()} true）。 */
    private final AtomicLong queuedDeliveries = new AtomicLong(0);

    /** spec → 预编译匹配器缓存上界：withStopped/withoutCapability 每次都会生成新 spec 实例，
     *  长生命周期 context 上必须有界，超限时整体清空（重编译仅影响性能，不影响语义）。 */
    private static final int MAX_MATCHER_CACHE_ENTRIES = 1024;

    /** spec → 预编译匹配器缓存（ApiSpec 不可变，实例即稳定 key；同一 spec 只编译一次）。 */
    private final ConcurrentMap<ApiSpec, ApiMatcher> matcherCache = new ConcurrentHashMap<>();

    public void dispatch(Route route, String pattern, RouteRuntime runtime) {
        dispatchCount.incrementAndGet();
        // 单次命中的耗时上下文：从事件线程进入派发起算，随链下传，由「结果」证据写出
        // 「命中 → 动作落地」耗时与 DELAY 实测延迟（见 HitTrace）。
        HitTrace trace = new HitTrace();
        // 1) 唯一 claim（防重放 / 防并发终结）
        RouteClaim claim = runtime.claims().tryClaim(route);
        if (claim == null) {
            // 同一 Route 已被其它 pattern 处理或已终结 → fail-open 放行，绝不重复处理
            RouteAction.fallback(route);
            return;
        }

        // 2) 读规则快照（无锁）
        ApiSpec spec = runtime.ruleSnapshot().specFor(pattern);
        if (spec == null) {
            // 规则已退役（代际切换 / 注销竞态窗口）→ fail-open
            runtime.claims().markTerminal(claim, false);
            RouteAction.fallback(claim, route);
            return;
        }

        // 3) 匹配条件过滤：条件不满足 → 终结本规则的 claim 并 fallback（链式裁决）。
        if (matcherCache.size() >= MAX_MATCHER_CACHE_ENTRIES) {
            matcherCache.clear();
        }
        ApiMatcher matcher = matcherCache.computeIfAbsent(spec, ApiMatcher::from);
        if (!matcher.matches(route.request())) {
            runtime.claims().markTerminal(claim, false);
            RouteAction.fallback(claim, route);
            return;
        }

        // 4) 单规则多能力位（参照 V1 RouteHandleType / PriorityPolicy）：同 pattern 的多条规则合并为一条，
        //    在 dispatcher 内按 executionOrder 统一编排，各能力位独立可停（stop* / 退役）。
        //    各能力位"字段就绪且未停止"才视为活跃；停止位直接跳过（链式裁决交给下一个 pattern）。
        boolean hasDelay = !spec.isStopped(RouteCapability.DELAY)
                && (spec.delayMs() > 0 || spec.delayMinMs() > 0 || spec.delayMaxMs() > 0);
        boolean hasModify = !spec.isStopped(RouteCapability.MODIFY_REQUEST) && spec.hasModifyFields();
        boolean hasMock = !spec.isStopped(RouteCapability.MOCK) && spec.hasMockFields();
        boolean hasMonitor = !spec.isStopped(RouteCapability.MONITOR) && spec.hasMonitorFields();
        // CAPTURE 是横切观测，不是可停止的能力位（无 RouteCapability.CAPTURE 枚举），
        // 故以 spec.captureActive() 单独判定；纯采集规则（.monitor() 不带断言）必须照常观测。
        // 注意 captureActive 而非 captureEnabled：由 .monitor() 默认带来的采集随 stopMonitor 失效，
        // 而显式 .capture(...) 仍保持"不随能力停止"的既有语义（否则 stopMonitor 会残留抢请求）。
        boolean hasCapture = spec.captureActive();

        if (!hasDelay && !hasModify && !hasMock && !hasMonitor && !hasCapture) {
            // 无任何活跃能力位（全部停止或纯无观测）→ 链式裁决交给下一个 pattern / 真实网络
            // （对齐旧 stop 语义：已停止能力位不作用于请求；能力未停止的 MONITOR/capture 才放行）。
            runtime.claims().markTerminal(claim, false);
            RouteAction.fallback(claim, route);
            return;
        }

        // 4.5) 统一观测（所有能力必经）：MONITOR 记录 + CAPTURE 采集。
        //      MONITOR 已停时 recordObservation 内部自动跳过其响应轮询；capture 维度不受影响。
        hitCount.incrementAndGet(); // 已通过匹配条件与停止判定 ⇒ 确为一次"命中"
        runtime.recordObservation(route.request(), spec);

        // 规则声明（describeCaptured）**只渲染一次**，日志与证据块共用：
        // 原实现两处各渲染一遍（日志一处 + recordHitEvidence 的 ruleLine 一处），且日志那处是
        // 参数**无条件求值** —— 即使 INFO 未开启也照样执行 StringBuilder + URL/体脱敏。
        // 本段位于 Playwright 事件线程（同一连接上所有请求串行经过），故按级别短路是必须的。
        Request request = route.request();
        String capturedRule = null;
        try {
            capturedRule = RouteDsl.describeCaptured(spec, request.method(), request.url());
        } catch (Throwable t) {
            // 请求句柄不可用（如测试替身）：日志与证据均降级，绝不影响派发链
            LOGGER.debug("[Route] rule description unavailable: {}", t.toString());
        }
        if (capturedRule != null && LOGGER.isInfoEnabled()) {
            LOGGER.info("[Route] captured {} route for '{}'{}", spec.capability(), spec.pattern(), capturedRule);
        }

        // 6) 上报命中证据（观测旁路）。挂点选在此处：本段"所有能力必经"—— DELAY / MODIFY_REQUEST /
        //    MOCK / MONITOR / CAPTURE 全部经过，一处即覆盖四种能力。落到哪里由 SPI 实现决定
        //    （pw-web-ui 提供 框架 实现：入队 + 主线程 flush）；无实现即静默空操作。
        //    正文＝【完整请求信息】（方法/URL/头/体；头值脱敏、体截断）+ 规则声明；命中时刻还没有响应，
        //    响应侧与"实际做了什么"由后续「结果」证据给出（MOCK/MODIFY/DELAY 见 reportOutcome，
        //    MONITOR/CAPTURE 由各自 sink 在定案时上报）。
        recordHitEvidence(spec, request, capturedRule == null ? null : capturedRule.trim());

        // 5) 时序编排：DELAY(1) → MODIFY(2) → MOCK(3，终结｜否则 resume 真实网络) → MONITOR(4，叠加观察，入口已记录)。
        //    单 handler 内异步链式执行：DELAY 挂起到点后继续 MODIFY / MOCK；MOCK 命中即短路 fulfill。
        try {
            Consumer<String> terminal = (modifiedBody) ->
                    mockOrResume(route, spec, claim, runtime, hasMock, modifiedBody, trace);
            Runnable afterDelay = () -> modifyStage(route, spec, claim, runtime, terminal);
            if (hasDelay) {
                dispatchDelayChain(route, spec, claim, runtime, afterDelay, trace);
            } else {
                afterDelay.run();
            }
        } catch (Throwable t) {
            // 事件线程兜底：任何未预期异常都不得让请求悬挂
            LOGGER.warn("[Route] dispatch failed for url='{}', pattern='{}': {}",
                    route.request().url(), pattern, t.toString());
            try {
                RouteAction.fallback(claim, route);
            } catch (Exception ignored) {
                LOGGER.trace("[Route] fallback after dispatch error ignored: {}", ignored.toString());
            }
            runtime.claims().markTerminal(claim, false);
        }
    }

    /**
     * 链尾：MOCK 命中 → fulfill 短路（经 {@link #dispatchMock}）；否则放行真实网络
     * （MODIFY 的 headers/method 与 modifiedBody 经此方法上路）。
     */
    private void mockOrResume(Route route, ApiSpec spec, RouteClaim claim, RouteRuntime runtime,
                              boolean hasMock, String modifiedBody, HitTrace trace) {
        // 事件线程先把请求句柄取好：resume 之后 Route 已终结，仍从句柄取"完整请求信息"最稳妥。
        Request request = route.request();
        if (hasMock) {
            dispatchMock(route, spec, claim, runtime, trace);
        } else if (spec.hasModifyFields() || modifiedBody != null) {
            // MODIFY 改了 headers/method/body → 经 ResumeOptions 上路（无修改则等价放行）。
            if (RouteAction.resume(route, spec, modifiedBody)) {
                claim.markIssued(); // 浏览器请求已转发真实网络；此后 fallback 必须抑制，防重复发送
            }
            runtime.claims().markTerminal(claim, true);
            reportOutcome(spec.capability().name() + " RESULT", spec, request, null, null, null,
                    "resume real network; " + modifyLine(spec, modifiedBody), trace);
        } else {
            // 纯放行（DELAY/MONITOR/无修改）：与原 MONITOR/DELAY 行为一致 = route.resume() 无参。
            if (RouteAction.resume(route)) {
                claim.markIssued(); // 浏览器请求已转发真实网络；此后 fallback 必须抑制，防重复发送
            }
            runtime.claims().markTerminal(claim, true);
            if (spec.capability() == RouteCapability.DELAY) {
                reportOutcome("DELAY RESULT", spec, request, null, null, null,
                        "delayed " + spec.delayMs() + "ms then resumed real network", trace);
            }
        }
    }

    // ── 路由证据（命中 / 结果）──

    /** 规则声明行（expectStatus / timeout / delay / mock 内容…），复用 {@link RouteDsl} 的既有格式化。 */
    private static String ruleLine(ApiSpec spec, Request request) {
        return RouteDsl.describeCaptured(spec,
                request == null ? "-" : request.method(),
                request == null ? "-" : request.url()).trim();
    }

    /**
     * 命中证据上报：<b>完整请求信息</b>（方法/URL/头/体）+ 规则声明。
     *
     * <p>旁路语义：构造失败一律退化为规则声明，绝不影响派发链（观测设施不得成为故障源）。</p>
     *
     * @param ruleLine 已渲染好的规则声明（由 {@link #dispatch} 计算一次后传入，避免同一命中重复渲染）；
     *                 为 {@code null} 时本方法自行兜底渲染一次
     */
    private static void recordHitEvidence(ApiSpec spec, Request request, String ruleLine) {
        String rule = ruleLine;
        if (rule == null) {
            // 兜底：dispatch 阶段渲染失败（请求句柄不可用/替身）——这里最多再试一次，仍失败则给占位
            try {
                rule = ruleLine(spec, request);
            } catch (Throwable ignored) {
                rule = "HIT (request info unavailable)";
            }
        }
        String detail;
        try {
            detail = CapturedApiCall.ofRequest(spec.pattern(), request, null, null, null, false, -1, false)
                    .detailWith("rule      : " + rule,
                            "stage     : HIT (outcome is reported by the matching 'RESULT' block)");
        } catch (Throwable t) {
            // 请求句柄不可用（如测试替身）→ 退化为纯规则声明，绝不向上抛
            detail = rule;
        }
        com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteEvidenceRegistry.record(
                spec.capability().name(), request == null ? null : request.url(), detail, request);
    }

    /**
     * 结果证据上报：请求信息 + 规则声明 + 实际动作（+ 伪造/改写后的响应，若有）+ <b>耗时</b>。
     *
     * <p>覆盖 MOCK / MODIFY_REQUEST / DELAY 三种"自己产出结果"的能力；MONITOR / CAPTURE 的响应侧结果
     * 由 {@code MonitorSink}/{@code CaptureSink} 在定案时上报。旁路：任何异常只记 DEBUG。</p>
     *
     * <p><b>耗时两行不可省</b>（{@code elapsed} / {@code delay}）：没有实测值，"这次延迟准不准、
     * 这条 mock 在框架里花了多久"就只能靠猜 —— 上一轮的 RESULT 块正因缺这两行而无法回答任何性能问题
     * （见 {@link HitTrace}）。DELAY 的 {@code actual} 含调度池排队时间，是判断调度是否被淹没的直接依据。</p>
     */
    private static void reportOutcome(String operation, ApiSpec spec, Request request,
                                      Integer status, Map<String, String> responseHeaders,
                                      String responseBody, String actionLine, HitTrace trace) {
        try {
            String result = status == null
                    ? "APPLIED (real response is reported by the matching MONITOR/CAPTURE block)"
                    : "FULFILLED (browser received status=" + status + ")";
            com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteEvidenceRegistry.record(
                    operation, request.url(),
                    CapturedApiCall.ofRequest(spec.pattern(), request, status, responseHeaders,
                                    responseBody, false, -1, false)
                            .detailWith("rule      : " + ruleLine(spec, request),
                                    "applied   : " + actionLine,
                                    "result    : " + result,
                                    trace == null ? null : trace.elapsedLine(),
                                    trace == null ? null : trace.delayLine()),
                    request);
        } catch (Throwable t) {
            LOGGER.debug("[Route] outcome evidence skipped (non-fatal): {}", t.toString());
        }
    }

    /**
     * 单次命中的耗时上下文：随派发链向下传递（DELAY → MODIFY → MOCK/放行），
     * 最终由 {@link #reportOutcome} 写成证据里的 {@code elapsed} / {@code delay} 两行。
     *
     * <p>起点是<b>进入派发</b>（含 claim、匹配、证据构造），所以 {@code elapsed} 是"浏览器请求 -> 框架动作落地"
     * 的实际停顿；{@code delay} 的 {@code actual} 从"投递调度之前"起算，因此<b>包含调度池排队</b> ——
     * 这是判断"延迟不准"是网络还是调度饱和的唯一直接证据（配合 {@code RouteDelayScheduler.rejectedCount()}）。</p>
     */
    private static final class HitTrace {

        private final long startNs = FrameworkClock.nanoTime();

        /** DELAY 申请值（-1 = 本次命中不是 DELAY）。 */
        private volatile long delayRequestedMs = -1L;

        /** DELAY 实测值（-1 = 尚未记录）。 */
        private volatile long delayActualMs = -1L;

        /** 「命中 → 动作落地」耗时（毫秒）。 */
        long elapsedMs() {
            return (FrameworkClock.nanoTime() - startNs) / 1_000_000L;
        }

        void markDelay(long requestedMs, long actualMs) {
            this.delayRequestedMs = requestedMs;
            this.delayActualMs = actualMs;
        }

        /** 耗时行（始终有值）。 */
        String elapsedLine() {
            return "elapsed   : " + elapsedMs() + "ms (route hit -> applied)";
        }

        /** 延迟实测行；非 DELAY 命中返回 {@code null}（{@code detailWith} 会跳过空行）。 */
        String delayLine() {
            if (delayRequestedMs < 0 || delayActualMs < 0) {
                return null;
            }
            long lag = delayActualMs - delayRequestedMs;
            return "delay     : requested=" + delayRequestedMs + "ms actual=" + delayActualMs
                    + "ms lag=" + (lag >= 0 ? "+" : "") + lag + "ms";
        }
    }

    /** MODIFY 的动作说明（改了哪些头 / 方法 / 体），供结果证据的 {@code applied} 行。 */
    private static String modifyLine(ApiSpec spec, String modifiedBody) {
        StringBuilder m = new StringBuilder(96);
        if (!spec.requestHeadersToSet().isEmpty()) {
            m.append("setHeader=").append(spec.requestHeadersToSet().keySet());
        }
        if (!spec.requestHeadersToRemove().isEmpty()) {
            m.append(m.length() > 0 ? " " : "").append("removeHeader=").append(spec.requestHeadersToRemove());
        }
        if (spec.modifyMethod() != null) {
            m.append(m.length() > 0 ? " " : "").append("method=").append(spec.modifyMethod());
        }
        if (modifiedBody != null) {
            m.append(m.length() > 0 ? " " : "").append("bodyModified=true");
        }
        return m.length() == 0 ? "no modified fields" : m.toString();
    }

    /**
     * 拦截响应的内容类型解析（<b>三档</b>，修复"字段替换静默失效"）：
     * <ol>
     *   <li>响应头（<b>大小写不敏感</b>且非空白）—— 正常路径；</li>
     *   <li>规则自身声明（{@code mockContentType}）—— 真实响应未带 content-type 时；</li>
     *   <li>体嗅探：去前导空白后以 {@code {} / [} 开头视为 JSON —— 头与声明都缺失时仍让替换生效。</li>
     * </ol>
     *
     * <p><b>为什么必须这样修</b>：原实现直接 {@code headers().get("content-type")}，一旦响应头缺失或键为
     * {@code Content-Type}，就得到 {@code null} ⇒ {@code FieldReplacer} 判为"非文本"⇒ <b>字段替换静默不生效</b>
     * （真实 E2E 实测：{@code replace field '$.enablePaymentPP' failed: content-type is <missing>}）。
     * 嗅探只认 JSON 起始符，<b>不猜二进制</b>（二进制仍按原语义明确失败并保留原体）。
     */
    private static String resolveInterceptContentType(Map<String, String> headers, ApiSpec spec, byte[] body) {
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && "content-type".equalsIgnoreCase(e.getKey())
                        && e.getValue() != null && !e.getValue().trim().isEmpty()) {
                    return e.getValue();
                }
            }
        }
        String declared = spec.mockContentType();
        if (declared != null && !declared.trim().isEmpty()) {
            LOGGER.debug("[Route] intercept content-type absent in response headers for pattern='{}'; "
                    + "falling back to the rule declaration '{}'", spec.pattern(), declared);
            return declared;
        }
        String sniffed = sniffJsonContentType(body);
        if (sniffed != null) {
            LOGGER.debug("[Route] intercept content-type unresolved for pattern='{}'; body starts like JSON, "
                    + "treating as {} so field replacements apply", spec.pattern(), sniffed);
        }
        return sniffed;
    }

    /** 体嗅探：忽略前导空白，以 {@code {} 或 {@code [} 开头即视为 JSON；否则 null（不猜二进制）。 */
    private static String sniffJsonContentType(byte[] body) {
        if (body == null) {
            return null;
        }
        for (byte b : body) {
            if (b == ' ' || b == '\t' || b == '\r' || b == '\n') {
                continue;
            }
            return b == '{' || b == '[' ? "application/json" : null;
        }
        return null;
    }

    /** MOCK：静态伪造直接 fulfill；intercept / 字段替换在调用线程就地执行。 */
    private void dispatchMock(Route route, ApiSpec spec, RouteClaim claim, RouteRuntime runtime, HitTrace trace) {
        // 事件线程取好请求句柄：fulfill 分支（就地执行）也要用同一份"完整请求信息"上报结果
        Request request = route.request();
        boolean hasStaticBody = hasStaticBody(spec);
        if (hasStaticBody && spec.mockReplacements().isEmpty()
                && spec.conditionalReplacements().isEmpty()) {
            RouteAction.fulfill(route, spec);
            runtime.claims().markTerminal(claim, true);
            // 证据描述区分两个体通道：字节体报字节数（字符串体报字符数），避免"body=empty"的误导
            int staticBytesLength = spec.mockBodyBytesLength();   // 只取长度：不为一行日志克隆大数组
            String bodyDesc = staticBytesLength > 0
                    ? staticBytesLength + " bytes"
                    : (spec.mockBody() == null ? "empty" : spec.mockBody().length() + " chars");
            reportOutcome("MOCK RESULT", spec, request, spec.mockStatus(), spec.mockHeaders(), spec.mockBody(),
                    "static fulfill (status=" + (spec.mockStatus() == null ? "default 200" : spec.mockStatus())
                            + ", body=" + bodyDesc + ")", trace);
            return;
        }
        // 需要 IO：intercept fetch（无静态体）或 字段替换（静态体 / 真实响应）
        if (!acquireIoSlot(claim, runtime)) {
            RouteAction.fallback(claim, route);
            runtime.claims().markTerminal(claim, false);
            return;
        }
        // 事件线程（此刻 Request 句柄仍有效）：为 intercept fetch 取好请求快照（值类型、复制 headers）；
        // 取响应用 runtime 所属 Context 的 APIRequestContext —— 不依赖任何 frame/Request 句柄。
        final RouteAction.RequestSnapshot fallbackSnapshot =
                hasStaticBody ? null : RouteAction.RequestSnapshot.of(route.request());
        final APIRequestContext fallbackCtx = hasStaticBody ? null : runtime.request();
        // ── O1：连接级单泵（就地执行，不派发 IO 池）────────────────────────────
        // intercept 取真实响应是**同步驱动调用**；而 Playwright 的 Connection 由"等待者线程"
        // 分发消息（ChannelOwner.processOneMessage → Connection.dispatch），其对象表 objects 与
        // 回调表 callbacks 都是**非线程安全**的 HashMap（1.63 上游逐行相同，见该版本源码）。
        // 派发到 IO 池 ⇒ 这条连接被"回调线程 + IO 池线程"（并发时还有主线程 UI 调用）同时驱动 ⇒
        // 命中竞态：假 "Object doesn't exist: xxx@" 与应答被误判丢弃（⇒ unroute 10s 超时 ⇒
        // 毒化 ⇒ RESET）。实测：把多个 fetch 彼此串行化无效（A/B 开与关失败数完全一致），
        // 因为并发方不只是 fetch —— 唯有"不再新增驱动线程"才能消除。
        // 代价：本线程阻塞约一次网络往返（数百 ms，受 RequestOptions 超时上限约束）。
        // 静态体分支（纯 CPU、无驱动调用）一并就地执行，行为等价。
        Runnable mockTask = () -> {
            if (claim.isTerminal()) {
                return;
            }
            try {
                if (hasStaticBody) {
                    // 静态体 + 字段替换：就地（调用线程）替换后 fulfill
                    Map<String, String> headers = new LinkedHashMap<>(spec.mockHeaders());
                    if (spec.mockContentType() != null) {
                        headers.put("content-type", spec.mockContentType());
                    }
                    String body = spec.mockBody();
                    if (body == null && spec.mockBodyBytes() != null) {
                        // 字节保真通道（非文本体），且规则声明了字段替换：替换对二进制"不适用"
                        // （FieldReplacer 契约：明确失败、保留原体，不猜测）。必须按原字节交付 ——
                        // 修复前本分支只取 spec.mockBody()（字节通道下为 null），会以"无体"fulfill
                        // 静默丢掉整个响应体：fromCaptured 的非文本采集记录 + replaceField 即会踩到。
                        byte[] bytes = spec.mockBodyBytes();
                        String ct = spec.mockContentType() == null ? "<missing>" : spec.mockContentType();
                        java.util.List<String> skipped = new java.util.ArrayList<>();
                        for (String path : spec.mockReplacements().keySet()) {
                            skipped.add("replace field '" + path + "' skipped: body is binary (" + ct
                                    + "); original bytes kept");
                        }
                        spec.conditionalReplacements().forEach(c -> skipped.add(
                                "conditional 'when " + c.whenPath() + "' skipped: body is not JSON (" + ct + ")"));
                        logReplacementFailures(spec.pattern(), skipped);
                        RouteAction.fulfillWithBody(route, spec.mockStatus(), headers, bytes);
                        runtime.claims().markTerminal(claim, true);
                        reportOutcome("MOCK RESULT", spec, request, spec.mockStatus(), headers, null,
                                "static bytes + as-is (replacePaths=" + spec.mockReplacements().keySet()
                                        + " not applicable to binary body, skipped=" + skipped.size() + ")", trace);
                        return;
                    }
                    FieldReplacer.ReplaceResult replaced = FieldReplacer.replace(
                            MediaType.parse(spec.mockContentType()), body, spec.mockReplacements(),
                            spec.conditionalReplacements());
                    logReplacementFailures(spec.pattern(), replaced.failures());
                    RouteAction.fulfillWithBody(route, spec.mockStatus(), headers, replaced.body());
                    runtime.claims().markTerminal(claim, true);
                    reportOutcome("MOCK RESULT", spec, request, spec.mockStatus(), headers, replaced.body(),
                            "static body + field replacement (replacePaths=" + spec.mockReplacements().keySet()
                                    + ", failures=" + replaced.failures().size() + ")", trace);
                    return;
                }
                // intercept：用事件线程取好的快照 + context.request() 取真实响应（不依赖 frame/Request 句柄）
                // fetchMs 计入结果证据：这是框架**在调用线程上就地**真做的一次网络往返（O1：不派发到
                // IO 池，以免并发驱动同一条连接），是 intercept 的主成本项。
                Optional<APIResponse> response = Optional.empty();
                long fetchStartNs = FrameworkClock.nanoTime();
                if (fallbackCtx != null && fallbackSnapshot != null) {
                    response = runtime.guarded().run("route.fetch",
                            () -> RouteAction.fetch(fallbackCtx, fallbackSnapshot));
                }
                long fetchMs = (FrameworkClock.nanoTime() - fetchStartNs) / 1_000_000L;
                if (response.isEmpty()) {
                    // fetch 失败 / 预算耗尽 → fail-open（若尚未被巡检兜底）
                    if (!claim.isTerminal()) {
                        RouteAction.fallback(claim, route);
                        runtime.claims().markTerminal(claim, false);
                    }
                    return;
                }
                claim.markIssued(); // 业务请求已通过 route.fetch() 发往上游客栈；此后 fallback 必须抑制，防重复发送
                APIResponse apiResponse = response.get();
                try {
                    if (spec.mockReplacements().isEmpty()
                            && spec.conditionalReplacements().isEmpty()) {
                        RouteAction.fulfillWithResponse(route, apiResponse);
                        runtime.claims().markTerminal(claim, true);
                        reportOutcome("MOCK RESULT", spec, request, apiResponse.status(), apiResponse.headers(), null,
                                "intercept: replay real response as-is "
                                        + "(fetch=" + fetchMs + "ms; body not read here;"
                                        + " full body in the matching CAPTURE block)", trace);
                        return;
                    }
                    //  body() 是协议调用：快照一次后同时供内容类型嗅探与字段替换使用，避免重复往返。
                    byte[] rawBody = apiResponse.body();
                    String contentType = resolveInterceptContentType(apiResponse.headers(), spec, rawBody);
                    MediaType mediaType = MediaType.parse(contentType);
                    String body = new String(rawBody, mediaType.charset());
                    FieldReplacer.ReplaceResult replaced = FieldReplacer.replace(mediaType, body, spec.mockReplacements(),
                            spec.conditionalReplacements());
                    logReplacementFailures(spec.pattern(), replaced.failures());
                    // 拦截路径只透传真实响应头：intercept 规则不可能声明 mockHeaders（build() 期即拒绝
                    // interceptResponse 与 static body/status/headers 组合，见 ApiSpec.Builder#build），
                    // 故此处无需、也不应合并 spec.mockHeaders()。
                    RouteAction.fulfillWithBody(route, apiResponse.status(), apiResponse.headers(), replaced.body());
                    runtime.claims().markTerminal(claim, true);
                    reportOutcome("MOCK RESULT", spec, request, apiResponse.status(), apiResponse.headers(),
                            replaced.body(),
                            "intercept real response + field replacement (replacePaths="
                                    + spec.mockReplacements().keySet()
                                    + ", failures=" + replaced.failures().size()
                                    + ", fetch=" + fetchMs + "ms)", trace);
                } finally {
                    // 响应体已消费（fulfill + 读 body/status/headers），立即释放句柄，
                    // 避免 body buffer 滞留至 GC/context 关闭（对原 route.fetch 与 replay 路径同时生效）
                    try {
                        apiResponse.dispose();
                        // 探针：登记"最近一次释放的响应"，供 fetch 失败时对照
                        // （见 RouteAction#noteApiResponseDisposed）。用已捕获的快照 URL，
                        // 不在 finally 里触碰 route 句柄——避免句柄回收反噬失败路径。
                        RouteAction.noteApiResponseDisposed(
                                fallbackSnapshot == null ? null : fallbackSnapshot.url());
                    } catch (Exception ignore) {
                        LOGGER.debug("[Route] apiResponse.dispose ignored: {}", ignore.toString());
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("[Route] mock task failed for url='{}', pattern='{}': {}",
                        route.request().url(), spec.pattern(), t.toString());
                if (!claim.isTerminal()) {
                    RouteAction.fallback(claim, route);
                    runtime.claims().markTerminal(claim, false);
                }
            }
        };
        mockTask.run();
    }

    /** 规则是否声明了静态伪造体（status / body / bytes / contentType / headers 任一非空）。 */
    private static boolean hasStaticBody(ApiSpec spec) {
        return spec.mockStatus() != null || spec.mockBody() != null
                || spec.mockBodyBytes() != null
                || spec.mockContentType() != null || !spec.mockHeaders().isEmpty();
    }

    /**
     * 已物化的真实响应（F5：DELAY+intercept 预取）。
     *
     * <p>在<b>调用线程</b>（泵线程）完成 fetch + 读 body + dispose 后，交付段不再触碰任何
     * 驱动句柄 —— 到点回调只做 {@code fulfillWithBody}（sendMessageAsync），零同步驱动调用。</p>
     */
    private record MaterializedResponse(int status, Map<String, String> headers, byte[] body, long fetchMs) {
    }

    /**
     * 调用线程就地物化真实响应（O1：不派发 IO 池，避免并发驱动同一条连接）。
     *
     * <p>与 {@link #dispatchMock} 的 intercept 分支同一语义（RequestSnapshot 值拷贝 +
     * {@code runtime.request()} 独立 HTTP 客户端），区别是这里<b>立即读 body</b>——
     * 因为 DELAY 到点后的交付只做 {@code fulfillWithBody}，body 必须在物化时刻取走。</p>
     *
     * @return 物化结果；fetch 失败 / 预算耗尽 / 响应不可用时返回 empty（调用方 fail-open）
     */
    private static Optional<MaterializedResponse> materializeResponse(Route route, ApiSpec spec, RouteRuntime runtime) {
        // 事件线程（此刻 Request 句柄仍有效）取快照（值类型、复制 headers）
        final RouteAction.RequestSnapshot snapshot = RouteAction.RequestSnapshot.of(route.request());
        final APIRequestContext ctx = runtime.request();
        long fetchStartNs = FrameworkClock.nanoTime();
        Optional<APIResponse> response = (ctx == null || snapshot == null)
                ? Optional.empty()
                : runtime.guarded().run("route.fetch", () -> RouteAction.fetch(ctx, snapshot));
        long fetchMs = (FrameworkClock.nanoTime() - fetchStartNs) / 1_000_000L;
        if (response.isEmpty()) {
            return Optional.empty();
        }
        APIResponse apiResponse = response.get();
        try {
            int status = apiResponse.status();
            Map<String, String> headers = new LinkedHashMap<>(apiResponse.headers());
            byte[] body = apiResponse.body();
            RouteAction.noteApiResponseDisposed(snapshot == null ? null : snapshot.url());
            return Optional.of(new MaterializedResponse(status, headers, body, fetchMs));
        } catch (Throwable t) {
            LOGGER.warn("[Route] materialize response failed for url='{}', pattern='{}': {}",
                    route.request().url(), spec.pattern(), t.toString());
            return Optional.empty();
        } finally {
            // 响应体已消费（status/headers/body 已读），立即释放句柄
            try {
                apiResponse.dispose();
            } catch (Exception ignore) {
                LOGGER.debug("[Route] apiResponse.dispose ignored: {}", ignore.toString());
            }
        }
    }

    /**
     * MODIFY 阶段（链路第 2 步）：无 body 级修改则直接入链尾（headers/method 由链尾 resume 应用）；
     * 有 body 级修改则<b>就地（调用线程）</b>做内容类型感知修改，再入链尾。链尾 {@link #mockOrResume} 据 MOCK 是否命中
     * 决定 fulfill 短路或 resume 真实网络。
     *
     * <p><b>O1b：本阶段就地执行</b>。{@code Request.postData()} / {@code Request.headers()} 都是<b>本地字段读</b>
     * （不产生驱动往返，见 vendored {@code RequestImpl} 实现），故无需 IO 池；反之若派发到 IO 池，链尾的
     * MOCK intercept 取真实响应（同步驱动调用）就会在<b>另一个线程</b>上泵同一条连接 —— 正是 O1 要消除的竞态来源。</p>
     */
    private void modifyStage(Route route, ApiSpec spec, RouteClaim claim, RouteRuntime runtime,
                             Consumer<String> terminal) {
        if (spec.bodyOps().isEmpty()) {
            // headers/method 由链尾 resume(route, spec, body) 统一应用，无需 IO
            terminal.accept(null);
            return;
        }
        if (!acquireIoSlot(claim, runtime)) {
            RouteAction.fallback(claim, route);
            runtime.claims().markTerminal(claim, false);
            return;
        }
        // O1b：就地执行（见方法 javadoc）——不派发 IO 池，避免链尾 MOCK 的同步 fetch 落到别的线程上。
        Runnable modifyTask = () -> {
            if (claim.isTerminal()) {
                return;
            }
            try {
                String postData = route.request().postData();
                if (postData == null) {
                    // 无请求体：无 body 可改，仍交链尾（含可能的 MOCK 短路），等价于原 resume(route, spec)
                    terminal.accept(null);
                    return;
                }
                String contentType = null;
                Map<String, String> headers = route.request().headers();
                if (headers != null) {
                    contentType = headers.get("content-type");
                }
                MediaType mediaType = MediaType.parse(contentType);
                RequestBodyModifier.ModifyResult result = RequestBodyModifier.modify(mediaType, postData, spec.bodyOps());
                for (String failure : result.failures()) {
                    LOGGER.warn("[Route] modify-body op failed for url='{}': {}", route.request().url(), failure);
                }
                // fail-open：部分操作失败也使用已应用部分（或原体）继续链，绝不悬挂
                terminal.accept(result.body());
            } catch (Throwable t) {
                LOGGER.warn("[Route] modify-body task failed for url='{}', pattern='{}': {}",
                        route.request().url(), spec.pattern(), t.toString());
                if (!claim.isTerminal()) {
                    try {
                        RouteAction.fallback(claim, route);
                    } catch (Exception ignored) {
                        LOGGER.trace("[Route] fallback ignored: {}", ignored.toString());
                    }
                    runtime.claims().markTerminal(claim, false);
                }
            }
        };
        modifyTask.run();
    }

    private static void logReplacementFailures(String pattern, List<String> failures) {
        for (String failure : failures) {
            LOGGER.warn("[Route] mock field replacement failed, pattern='{}': {}", pattern, failure);
        }
    }

    /**
     * DELAY 阶段（链路第 1 步）：事件线程返回 pending（Router.PendingHandler → 驱动挂起请求），
     * 由 RouteDelayScheduler.delay 到点后执行 {@code afterDelay} 继续链路（MODIFY → MOCK / 真实网络）。
     * sweep 超龄兜底在延迟窗口内仍生效（sweep 35s > delay 上限 30s，无悬挂风险）。
     *
     * <p>对照 playwright-java-1.62.0 {@code Router.handle}：handler 返回时未终结且未 fallback →
     * 返回 {@code PendingHandler}，请求由驱动侧挂起，只能被后续异步终结（本方法的延迟回调）或 sweep 兜底放行——
     * 因此<b>绝不允许在调度延迟任务之后立即 resume</b>（历史缺陷：立即放行导致 delay 空操作）。</p>
     *
     * <p><b>DELAY + intercept MOCK 组合（F5，2026-10-10 修复）</b>：该组合下链尾的 MOCK 需要取真实响应
     * （同步驱动调用）。若放到点回调里执行，fetch 会落在<b>调度器线程</b>——与主线程并发驱动同一条连接，
     * 重新打开 O1/O1b 已消除的竞态面。修法：<b>调用线程预取物化</b>（{@link #materializeResponse}：
     * fetch + status/headers/body bytes + dispose，仍经 GuardedRunner 有界），到点回调只做
     * {@code fulfillWithBody}（sendMessageAsync）→ <b>交付段零同步驱动调用</b>。
     * 权衡（显式化）：① 物化多读一次 body（intercept 本就 fetch，读 body 是必须的）；② 延迟计时从
     * 物化完成后起算，浏览器感知延迟 ≈ fetchMs + delayMs（≥ delayMs，断言"延迟生效"仍成立）。</p>
     */
    private void dispatchDelayChain(Route route, ApiSpec spec, RouteClaim claim, RouteRuntime runtime,
                                    Runnable afterDelay, HitTrace trace) {
        if (!acquireIoSlot(claim, runtime)) {
            RouteAction.fallback(claim, route);
            runtime.claims().markTerminal(claim, false);
            return;
        }
        long delay = spec.delayMs();
        if (spec.delayMinMs() > 0) {
            // 随机延迟模式（对齐现有 RouteDsl.randomDelay）：[min, max] 内随机。
            // 钳制下限与区间：min>max 或负值配置失误时不得产生负延迟（负延迟=立即放行=delay 失效）。
            long min = Math.max(0, spec.delayMinMs());
            long max = Math.max(min, spec.delayMaxMs());
            delay = min + (long) (Math.random() * (max - min));
        }
        final long effectiveDelay = Math.min(delay, MAX_DELAY_MS);
        final long requestedMs = effectiveDelay;
        // F5：DELAY + intercept MOCK → 调用线程预取物化，到点回调只 fulfillWithBody（零同步驱动调用）
        if (spec.hasMockFields() && !hasStaticBody(spec)) {
            dispatchDelayIntercept(route, spec, claim, runtime, effectiveDelay, requestedMs, trace);
            return;
        }
        // P1-4：DELAY 调度本身 O(1)（一次 route-delay 线程池任务），不再经 io 池中转——
        // 直接在当前 dispatch 线程投到 RouteDelayScheduler（消除无意义的 io 线程 hop）。
        // RouteDelayScheduler.delay 对调度拒绝 fail-open（任务丢弃由 sweep 兜底，绝不抛回事件线程）。
        if (claim.isTerminal()) {
            return; // sweep 已兜底（fallback 已放行）
        }
        // 计时起点取"投递调度之前"：实测值因此同时含调度池排队时间 —— 正是要观测的"延迟是否准时"。
        final long scheduledNs = FrameworkClock.nanoTime();
        com.hsbc.cmb.hk.dbb.automation.framework.route.exec.RouteDelayScheduler
                .delay(effectiveDelay, () -> {
                    if (claim.isTerminal()) {
                        return; // sweep already settled (fallback resumed)
                    }
                    trace.markDelay(requestedMs, (FrameworkClock.nanoTime() - scheduledNs) / 1_000_000L);
                    //  2026-10-15 定稿（默认 main 队列）：默认走下方 if 分支 —— 到点回调只入队
                    //  （enqueueMainAction），resume 由 main drain 串行执行（零非 main 协议调用，
                    //  消除调度线程写 Connection 的并发窗口）。UI 及时性约束：业务 UI 等待须改用
                    //  RouteDsl.waitForUiFunction（循环 drain + 短窗口 waitForFunction）；继续用原生
                    //  page.waitForFunction 会因 main 阻塞在等待中无人 drain 而挂死（E2E run-b 实证 15s 超时）。
                    //  opt-out（setDelayDeliveryMainQueue(false)）：调度线程直发 resume/fulfill（sendMessageAsync，
                    //  不泵连接）；Connection 写入无锁 ⇒ 直发存在理论并发窗口，E2E 三连绿实证低概率，
                    //  Java Playwright 无 async handler API 的固有代价，文档化接受（fail-open 兜底）。
                    if (delayDeliveryMainQueue) {
                        queuedDeliveries.incrementAndGet();
                        runtime.enqueueMainAction(() -> {
                            if (claim.isTerminal()) {
                                return;
                            }
                            afterDelay.run();
                        });
                    } else {
                        directedDeliveries.incrementAndGet();
                        afterDelay.run();
                    }
                });
    }

    /**
     * F5：DELAY + intercept MOCK 的专用交付链 —— 调用线程物化，到点回调零驱动调用。
     *
     * <p>时序：acquireIoSlot（挂起额度）→ <b>调用线程</b> {@link #materializeResponse}
     * （fetch + 读 body + dispose，O1 单泵）→ 调度 delay → 到点回调只做
     * {@code fulfillWithBody} + 终结 + 证据（全程 sendMessageAsync，不泵连接）。</p>
     */
    private void dispatchDelayIntercept(Route route, ApiSpec spec, RouteClaim claim, RouteRuntime runtime,
                                        long effectiveDelay, long requestedMs, HitTrace trace) {
        Optional<MaterializedResponse> materialized = materializeResponse(route, spec, runtime);
        if (materialized.isEmpty()) {
            // 物化失败 / 预算耗尽 → fail-open
            if (!claim.isTerminal()) {
                RouteAction.fallback(claim, route);
                runtime.claims().markTerminal(claim, false);
            }
            return;
        }
        final MaterializedResponse mat = materialized.get();
        claim.markIssued(); // 物化阶段已 route.fetch() 发往上游客栈；deliver 将 fulfill，fallback 必须抑制
        // P1-4：DELAY 调度本身 O(1)，不再经 io 池中转（同 dispatchDelayChain）。RouteDelayScheduler.delay fail-open。
        if (claim.isTerminal()) {
            return; // sweep 已兜底
        }
        final long scheduledNs = FrameworkClock.nanoTime();
        com.hsbc.cmb.hk.dbb.automation.framework.route.exec.RouteDelayScheduler
                .delay(effectiveDelay, () -> {
                    if (claim.isTerminal()) {
                        return; // sweep already settled (fallback resumed)
                    }
                    trace.markDelay(requestedMs, (FrameworkClock.nanoTime() - scheduledNs) / 1_000_000L);
                    //  2026-10-15 定稿（默认 main 队列）：默认走下方 if 分支 —— 到点只入队（enqueueMainAction），
                    //  fulfillWithBody 由 main drain 串行执行（零非 main 协议调用，消除调度线程写 Connection 并发窗口）。
                    //  opt-out（setDelayDeliveryMainQueue(false)）：调度线程直发 fulfillWithBody（sendMessageAsync，
                    //  不泵连接）。交付段：纯 sendMessageAsync（fulfillWithBody），零同步驱动调用 —— 不泵连接。
                    Runnable deliver = () -> {
                        if (claim.isTerminal()) {
                            return;
                        }
                        RouteAction.fulfillWithBody(route, mat.status(), mat.headers(), mat.body());
                        runtime.claims().markTerminal(claim, true);
                        reportOutcome("MOCK RESULT", spec, route.request(), mat.status(), mat.headers(), null,
                                "delay+intercept: materialized on calling thread, delivered after "
                                        + effectiveDelay + "ms (fetch=" + mat.fetchMs() + "ms; no driver call at delivery)",
                                trace);
                    };
                    if (delayDeliveryMainQueue) {
                        queuedDeliveries.incrementAndGet();
                        runtime.enqueueMainAction(deliver);
                    } else {
                        directedDeliveries.incrementAndGet();
                        deliver.run();
                    }
                });
    }

    /**
     * 占用挂起额度并将 claim 置为 IO_AWAIT。
     * 幂等：链路中途（DELAY 已占用额度）的后续阶段（MODIFY/MOCK）复用同一额度，避免双占导致页面批量假死。
     */
    private boolean acquireIoSlot(RouteClaim claim, RouteRuntime runtime) {
        if (claim.isIoAwait()) {
            return true; // 已在挂起额度中（如 DELAY 已在链中占用）→ 复用，不重复占额
        }
        if (!runtime.pending().tryAcquire()) {
            return false;
        }
        if (!claim.toIoAwait()) {
            // 极端防御：claim 已被并发终结（事件线程独占下不应发生）→ 归还额度
            runtime.pending().release();
            return false;
        }
        return true;
    }

    /** T1：进入分发器的请求数（"下发次数"）。 */
    public long dispatchCount() {
        return dispatchCount.get();
    }

    /** T1：命中规则条件并触发能力的请求数（"路由命中数"）。 */
    public long hitCount() {
        return hitCount.get();
    }

    /** DELAY 到点后直接交付（调度线程 resume）的次数（P0-1 度量）。 */
    public long directedDeliveries() {
        return directedDeliveries.get();
    }

    /** DELAY 到点后入 main 队列、由业务线程 drain 交付的次数（P0-1 度量）。 */
    public long queuedDeliveries() {
        return queuedDeliveries.get();
    }
}
