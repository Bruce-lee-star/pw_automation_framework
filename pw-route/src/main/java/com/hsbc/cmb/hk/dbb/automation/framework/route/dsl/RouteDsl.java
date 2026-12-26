package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.route.RouteEngine;
import com.hsbc.cmb.hk.dbb.automation.framework.route.RouteRuntime;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteScope;
import com.hsbc.cmb.hk.dbb.automation.framework.route.monitor.CapturedApiCall;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Route DSL —— 流式构建路由规则并注册到 per-context 运行时。
 *
 * <p>与现有 {@code RouteDsl} 的差异（并发安全契约）：
 * <ul>
 *   <li>{@code register()} 返回 {@link AutoCloseable} 句柄（对应 Playwright 原生
 *       {@code route()} 返回的句柄），可精确注销，不再需要全局 unroute 守护线程；</li>
 *   <li>同 pattern 后注册覆盖先注册（replace 语义），由不可变代际快照原子切换，无规则链合并竞态；
 *       匹配条件不满足的请求走驱动级 fallback，自动落到下一个匹配 pattern 的规则（链式裁决）；</li>
 *   <li>注册动作本身只做内存操作 + 原生 route() 绑定，注册/注销不触发全局状态清理。</li>
 * </ul>
 *
 * <p><b>采集默认开启</b>：{@code .monitor()} 段默认即采集（记录 + 响应体，响应体<b>整份保留、不截断</b>，
 * 供业务"取整响应改指定节点后当 mock 回放"），{@code captureBodyLimitBytes} 仅保留 DSL 配置位、不参与截断；
 * 业务层无需再写 {@code .capture()} / {@code .captureBody(true)}；要关闭用 {@code .capture(false)} / {@code .captureBody(false)}。
 * 该默认被视为"隐式采集"，随 MONITOR 能力一起失效（{@code stopMonitor} 后不再采集、也不再抢请求）；
 * 显式 {@code .capture(...)} 保持"横切观测、不随能力停止"的既有语义。
 * 采集结果可经 {@code peekCaptured}/{@code dumpCaptured}（pw-route 门面）或 SPI 只读视图查询。
 *
 * <p><b>能力组合与优先级（业务视角）</b>——四种能力各管一段，终结者只有两个
 * （{@code MOCK.fulfill} 或 {@code resume(真实网络)}，一个请求只有一个终结）：
 * <pre>
 * 阶段 0 观测声明  MONITOR  横切：先声明、最后生效；永不 own 终结（断言/采集"最终交付的响应"）
 * 阶段 1 时序      DELAY    决定"何时结算"（handler 返回 pending，到点才终结）
 * 阶段 2 请求变形  MODIFY   决定"后端看到什么"（headers/method/body；本地读 + 纯函数）
 * 阶段 3 响应决策  MOCK     决定"交付什么内容"：static 短路 / intercept 取真实体后改写
 *                  resume   放行真实网络
 * 判定要点：MOCK 拥有"内容决策权"，DELAY 拥有"时序决策权" —— 故二者并存时，
 * "取真实响应/改写"应在 DELAY 挂起之前、在持有连接约束的线程上完成（见 RouteDispatcher 的 O1/O1b）。
 * </pre>
 * <p>组合合法性（✓ 语义正确；⚠ 已知限制）：
 * <pre>
 *  MONITOR  MODIFY  DELAY  MOCK       业务场景                        状态
 *    ✓                         观测/断言真实响应                    ✓
 *    ✓        ✓                强制请求头后断言真实响应             ✓
 *    ✓                  static   短路夹具并断言"夹具"（非真实体）    ✓ 注意断言对象
 *    ✓                  intercept 真实响应改字段后断言              ✓
 *             ✓          any      改请求 + 决定响应                  ✓
 *                     ✓  static     慢交付夹具（测 loading/超时）     ✓
 *                     ✓  intercept  慢交付"真实+改写"               ✓ fetch 在调用线程物化（见 RouteDispatcher）
 *             ✓        ✓           延迟释放改写后的请求             ✓
 *    ✓        ✓        ✓  intercept 全组合                         ✓
 *                     ✓            纯限速                           ✓
 * </pre>
 * <p>两条最易误用点：① {@code MONITOR 的响应断言 + static MOCK} ⇒ 断言对象是<b>夹具</b>而非真实响应
 * （合法，但极易误判为"没生效"）；② {@code interceptResponse()} 与静态 {@code status/body/headers}
 * <b>互斥</b>（build 期 fail-fast）。
 *
 * <p><b>采集 → 回放</b>：{@code MockDsl.fromCaptured(...)} 把采集记录（或 SPI 只读视图）转为 Mock 规则，
 * 语义是<b>注册期即时快照</b> —— 不留存任何采集载体 / 临时文件引用，故采集器的 {@code reset()} 与驱逐
 * 不会影响已注册的回放规则（契约见 {@code CapturedBody}）。文本体走文本通道；<b>非文本体走字节保真
 * 通道</b>逐字节回放（历史实现经 UTF-8 往返会损坏二进制）。
 *
 * <p><b>标准 HAR 回放门面</b>：{@link #playbackHar(Page, Path)} /
 * {@link #playbackHar(BrowserContext, Path)}（及带 {@link HarPlaybackOptions} 的重载）把框架自有
 * options 映射到 Playwright {@code routeFromHAR(path, options)}，不对外暴露原生 options 类型；
 * 覆盖 update / url / notFound / updateContent / updateMode 全部非谓词选项。
 * Playwright 1.65 没有按 HAR 精确撤销的原生 API，故本门面不返回假句柄：回放规则随
 * context/page 生命周期统一回收。HAR 录制由 web 层 {@code ScenarioHarRecorder} 负责。
 *
 * <p>示例：
 * <pre>{@code
 * // MONITOR（fail-open，绝不影响请求）
 * List<AutoCloseable> registrations = new ArrayList<>();
 * registrations.add(RouteDsl.on(context)
 *     .api("/api/users/**").monitor().expectStatus(200).expectJsonPath("$.code", 0).register());
 *
 * // MOCK 静态伪造 + 匹配条件
 * registrations.add(RouteDsl.on(context)
 *     .api("/api/login").onlyApi().matchMethod("POST")
 *     .mock().status(200).body("{\"token\":\"t\"}").contentType("application/json").register());
 *
 * // 场景内持续生效，到 BrowserContext 关闭时自动清理
 * registrations.add(RouteDsl.on(context)
 *     .api("/api/user").modifyRequest().setRequestHeader("X-Env", "mock").register());
 *
 * // DELAY（IO 线程延迟放行，事件线程不阻塞）
 * registrations.add(RouteDsl.on(context)
 *     .api("/api/pay/**").delay(3).done().start());
 *
 * // 场景 teardown 中关闭所有显式持有的句柄；Context 关闭时也会自动清理绑定。
 * for (AutoCloseable registration : registrations) registration.close();
 * }</pre>
 *
 * <p><b>scenario 级语义（每 case 重建 Context）</b>：web 层在每个 scenario 的 {@code testFinished} 对 Context 调
 * {@code clearContext}，而 V2 的该挂点会<b>关闭整个 per-context 运行时</b> —— 故<b>默认 route 规则
 * 不跨 scenario 保留</b>（每个 scenario 起点 runtime 被重建、规则为空）。需要"保留 Context 与 runtime、
 * 只确定性清空规则"时用 {@link #clearRules(BrowserContext)}；只想注销自己注册的几条规则，持有
 * {@code register()} 返回的 {@link AutoCloseable} 句柄调 {@code close()} 即可（两条路径都不触碰
 * Context 生命周期）。
 */
public final class RouteDsl {

    private static final Logger LOGGER = LoggerFactory.getLogger(RouteDsl.class);

    private final BrowserContext context;
    private final List<ApiSpec> pending = new ArrayList<>();
    /** 本 DSL 已注册的合并句柄（HTTP + WebSocket；实例 clear() 注销用）。 */
    private final List<AutoCloseable> registered = new ArrayList<>();

    RouteDsl(BrowserContext context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    /** 绑定 BrowserContext（独立 DSL 实例；句柄需自行持有或在 context 关闭时自动清理）。 */
    public static RouteDsl on(BrowserContext context) {
        return new RouteDsl(context);
    }

    /** 绑定 Page（自动取 page.context()）。 */
    public static RouteDsl on(Page page) {
        Objects.requireNonNull(page, "page");
        return new RouteDsl(page.context());
    }

    /**
     * 把 codegen 生成的 API 案例期望规格注册为 MONITOR 断言（数据 → 行为桥）。
     *
     * <p>规格键对齐 {@code API_EXPECTATIONS}：{@code pattern} / {@code method} /
     * {@code expectStatus} / {@code expectJsonPath}。期望与实际响应不符由框架定案为
     * <b>测试用例失败</b>（{@code RouteAssertionFailure}），与 baseline/candidate 比对差异正交，
     * 不受 {@code api.migration.ignore.paths} 影响。方法签名不暴露 Playwright 类型，
     * 业务层可直接在已绑定的 {@code RouteDsl} 实例上消费生成的期望表。</p>
     */
    public AutoCloseable applyExpectation(Map<String, Object> spec) {
        Objects.requireNonNull(spec, "spec");
        String pattern = expectationText(spec.get("pattern"));
        if (pattern.isEmpty()) {
            throw new IllegalArgumentException("API expectation requires non-blank pattern");
        }
        Object status = spec.get("expectStatus");
        Object jsonPath = spec.get("expectJsonPath");
        if (status == null && !(jsonPath instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("API expectation requires expectStatus or expectJsonPath");
        }
        MonitorDsl monitor = api(pattern).monitor();
        String method = expectationText(spec.get("method"));
        if (!method.isEmpty()) {
            monitor.matchMethod(method);
        }
        if (status instanceof Number n) {
            monitor.expectStatus(n.intValue());
        } else if (status instanceof String s && !s.isBlank()) {
            monitor.expectStatus(Integer.parseInt(s.trim()));
        } else if (status != null) {
            throw new IllegalArgumentException("Unsupported expectStatus: " + status.getClass().getSimpleName());
        }
        if (jsonPath instanceof Map<?, ?> paths) {
            for (Map.Entry<?, ?> entry : paths.entrySet()) {
                if (entry.getKey() == null) {
                    throw new IllegalArgumentException("API expectation requires non-null jsonPath key");
                }
                monitor.expectJsonPath(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return monitor.register();
    }

    private static String expectationText(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    /**
     * 开启一个<b>规则会话</b>：在一次场景 / 步骤内连续注册多条规则，结束时一次性精准注销。
     *
     * <p>会话是 {@link AutoCloseable}：业务层可在 try-with-resources 中批量注册，退出作用域即精准清理；
     * 即便<b>忘了关闭</b>，所属 {@code BrowserContext} 关闭时 runtime 也会整体回收（不泄漏）。
     * 与直接 {@code on(ctx)...register()} 的区别：会话把每条规则返回的句柄自动汇总，
     * 无需业务层手工维护 {@code List<AutoCloseable>}。</p>
     *
     * @see RouteSession
     */
    public static RouteSession session(BrowserContext context) {
        return new RouteSession(context);
    }

    /** 绑定 Page 的规则会话（自动取 page.context()）。 */
    public static RouteSession session(Page page) {
        Objects.requireNonNull(page, "page");
        return new RouteSession(page.context());
    }

    /**
     * 本 DSL 实例的 WebSocket 路由入口：注册返回的句柄会并入本实例 {@link #clear()} 的清理范围。
     */
    public WebSocketRouteDsl websocket() {
        return WebSocketRouteDsl.on(context, registered::add);
    }

    /**
     * 绑定 WebSocket 匹配串的规则入口（String 路径或完整 URL glob）：写法与 HTTP
     * {@code api(pattern).monitor()} 对齐，例如 {@code RouteDsl.on(ctx).websocket("/ws/echo").monitor()...register()}。
     * 路径串（如 {@code /ws/echo}）由框架层按实际 URL 的 path 匹配，无需手写 {@code **}。
     */
    public WebSocketRouteScope websocket(String glob) {
        return new WebSocketRouteScope(websocket(), glob);
    }

    /** 绑定 URL 正则的 WebSocket 规则入口（Pattern）。 */
    public WebSocketRouteScope websocket(Pattern glob) {
        return new WebSocketRouteScope(websocket(), glob);
    }

    // ── 标准 HAR 回放门面（录制由 web 层 ScenarioHarRecorder 负责）──

    /** HAR 未命中策略（框架自有类型，不暴露 Playwright 原生枚举）。 */
    public enum HarNotFoundAction {
        /** 未命中即 abort（Playwright 默认）。 */
        ABORT,
        /** 未命中交给下一个 handler / 真实网络（fallback）。 */
        FALLBACK
    }

    /** HAR 更新时资源内容策略（仅在 {@code update=true} 时有意义）。 */
    public enum HarUpdateContentPolicy {
        EMBED,
        ATTACH
    }

    /** HAR 更新时记录模式（仅在 {@code update=true} 时有意义）。 */
    public enum HarUpdateMode {
        MINIMAL,
        FULL
    }

    /**
     * 框架自有 HAR 回放选项：<b>不暴露 Playwright 原生 options 类型</b>，覆盖
     * {@code routeFromHAR} 的全部非谓词选项。
     *
     * @param update        是否以真实响应回写 HAR（映射到底层 {@code setUpdate(boolean)}）
     * @param urlFilter     可选 URL 匹配（glob 或正则字符串；null 表示不设置底层 url 选项）
     * @param notFound      未命中策略（null 沿用 Playwright 默认 ABORT）
     * @param updateContent 更新内容策略（null 沿用 Playwright 默认）
     * @param updateMode    更新模式（null 沿用 Playwright 默认 MINIMAL）
     */
    public record HarPlaybackOptions(boolean update, String urlFilter,
                                     HarNotFoundAction notFound,
                                     HarUpdateContentPolicy updateContent,
                                     HarUpdateMode updateMode) {
        /** 默认回放：不更新 HAR、不过滤 URL、全部选项沿用原生默认。 */
        public static final HarPlaybackOptions DEFAULT =
                new HarPlaybackOptions(false, null, null, null, null);

        /** 兼容两参写法：其余选项沿用原生默认。 */
        public HarPlaybackOptions(boolean update, String urlFilter) {
            this(update, urlFilter, null, null, null);
        }
    }

    /**
     * Page 维度的标准 HAR 回放（默认不更新、不过滤 URL）。
     *
     * <p>内部调用 {@code page.routeFromHAR(path, options)}。Playwright 1.65 的
     * {@code routeFromHAR} 不返回可注销句柄，也没有按 HAR 精确撤销的 API，故本门面<b>不返回
     * 假句柄</b>：HAR 回放规则与 context/page 生命周期一致，由页面关闭统一回收。</p>
     */
    public static void playbackHar(Page page, Path harFile) {
        playbackHar(page, harFile, HarPlaybackOptions.DEFAULT);
    }

    /**
     * BrowserContext 维度的标准 HAR 回放（默认不更新、不过滤 URL）。
     *
     * <p>生命周期语义同 {@link #playbackHar(Page, Path)}：规则随 context 关闭回收。</p>
     */
    public static void playbackHar(BrowserContext context, Path harFile) {
        playbackHar(context, harFile, HarPlaybackOptions.DEFAULT);
    }

    /** Page 维度 HAR 回放（框架自有 options；原生映射只在门面内部完成）。 */
    public static void playbackHar(Page page, Path harFile, HarPlaybackOptions options) {
        Objects.requireNonNull(page, "page");
        Objects.requireNonNull(harFile, "harFile");
        Objects.requireNonNull(options, "options");
        page.routeFromHAR(harFile, toPageHarOptions(options));
    }

    /** BrowserContext 维度 HAR 回放（框架自有 options；原生映射只在门面内部完成）。 */
    public static void playbackHar(BrowserContext context, Path harFile, HarPlaybackOptions options) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(harFile, "harFile");
        Objects.requireNonNull(options, "options");
        context.routeFromHAR(harFile, toContextHarOptions(options));
    }

    private static Page.RouteFromHAROptions toPageHarOptions(HarPlaybackOptions options) {
        Page.RouteFromHAROptions nativeOptions = new Page.RouteFromHAROptions();
        applyHarOptions(options,
                nativeOptions::setUpdate,
                nativeOptions::setUrl,
                nativeOptions::setNotFound,
                nativeOptions::setUpdateContent,
                nativeOptions::setUpdateMode);
        return nativeOptions;
    }

    private static BrowserContext.RouteFromHAROptions toContextHarOptions(HarPlaybackOptions options) {
        BrowserContext.RouteFromHAROptions nativeOptions = new BrowserContext.RouteFromHAROptions();
        applyHarOptions(options,
                nativeOptions::setUpdate,
                nativeOptions::setUrl,
                nativeOptions::setNotFound,
                nativeOptions::setUpdateContent,
                nativeOptions::setUpdateMode);
        return nativeOptions;
    }

    private static void applyHarOptions(HarPlaybackOptions options,
                                        java.util.function.Consumer<Boolean> setUpdate,
                                        java.util.function.Consumer<String> setUrl,
                                        java.util.function.Consumer<com.microsoft.playwright.options.HarNotFound> setNotFound,
                                        java.util.function.Consumer<com.microsoft.playwright.options.RouteFromHarUpdateContentPolicy> setUpdateContent,
                                        java.util.function.Consumer<com.microsoft.playwright.options.HarMode> setUpdateMode) {
        setUpdate.accept(options.update());
        if (options.urlFilter() != null) {
            setUrl.accept(options.urlFilter());
        }
        if (options.notFound() != null) {
            setNotFound.accept(com.microsoft.playwright.options.HarNotFound.valueOf(options.notFound().name()));
        }
        if (options.updateContent() != null) {
            setUpdateContent.accept(com.microsoft.playwright.options.RouteFromHarUpdateContentPolicy
                    .valueOf(options.updateContent().name()));
        }
        if (options.updateMode() != null) {
            setUpdateMode.accept(com.microsoft.playwright.options.HarMode.valueOf(options.updateMode().name()));
        }
    }

    /** 绑定的 BrowserContext（类型安全，不再以 Object 擦除返回）。 */
    @SuppressFBWarnings("EI_EXPOSE_REP")
    public BrowserContext getContext() {
        return context;
    }

    /** UI 条件等待的短窗口切分（毫秒）：每轮先 drain main 队列，再等至多一个短窗口。 */
    private static final long UI_WAIT_SLICE_MS = 250L;

    /**
     * UI 条件等待（2026-10-15：main 队列已成为 DELAY 交付默认，无需显式启用）：内部循环「drain + 短窗口 waitForFunction」。
     *
     * <p><b>配套约束（必需）</b>：DELAY 默认走 main 队列 —— delay 到点回调只入队，由 main 线程执行
     * resume/fulfill（零非 main 协议调用）。本方法在等待循环中周期
     * {@code RouteEngine.drainMainThreadActions(page.context())}：delay 到点（≤250ms 滞后）后
     * resume 在 main 串行执行，挂起请求恢复、UI 条件随后满足。改用本方法替代原生
     * {@code page.waitForFunction} 是 DELAY + UI 等待唯一安全路径。</p>
     *
     * <p><b>行为等效</b>{@code page.waitForFunction(...)}：条件满足即返回；总超时抛
     * {@code TimeoutError}（含总超时说明）。<b>配套约束</b>：入队模式必须配套本方法 —— 继续用
     * 原生 {@code page.waitForFunction} 时，main 阻塞在等待中无人 drain，resume 永不执行
     * （E2E run-b 实证 15s 超时）。本方法在等待循环中持续 drain main 队列。</p>
     *
     * @param page          目标页面（取 page.context() 的 runtime）
     * @param pageFunction  等待的 JS 条件（同 {@code page.waitForFunction} 参数）
     * @param arg           JS 参数（可 null）
     * @param timeoutMs     总超时（毫秒，≤0 视为立即判定一次）
     */
    public static void waitForUiFunction(Page page, String pageFunction, Object arg, long timeoutMs) {
        Objects.requireNonNull(page, "page");
        Objects.requireNonNull(pageFunction, "pageFunction");
        long effectiveTimeoutMs = Math.max(0L, timeoutMs);
        if (timeoutMs <= 0L) {
            // 立即判定一次：同步求值 JS 条件（不依赖 Playwright waitForFunction 的毫秒窗口，
            // 避免 1ms 窗口尚未完成求值就超时导致条件明明为 true 仍抛错）。
            RouteEngine.drainMainThreadActions(page.context());
            com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteAssertionCheckpoint
                    .checkNow(page.context());
            Object satisfied = page.evaluate(
                    "(arg) => { const f = (" + pageFunction + "); const v = typeof f === 'function' ? f(arg) : f;"
                            + " return Promise.resolve(v).then(function(x){ return !!x; }); }",
                    arg);
            if (Boolean.TRUE.equals(satisfied)) {
                return;
            }
            throw new com.microsoft.playwright.TimeoutError(
                    "waitForUiFunction timed out after " + timeoutMs + "ms: " + pageFunction);
        }
        long deadlineNs = FrameworkClock.nanoTime() + effectiveTimeoutMs * 1_000_000L;
        while (true) {
            // main 业务 seam：执行入队的 DELAY resume/fulfill（方案 B 可选启用通道）
            RouteEngine.drainMainThreadActions(page.context());
            // UI 等待切片是业务线程安全点：本 case 的 MONITOR 断言一旦定案立即判红，
            // 不再等整个 waitFor 超时/步骤结束；按 page.context() 隔离，不牵连并行 case。
            com.hsbc.cmb.hk.dbb.automation.framework.common.route.RouteAssertionCheckpoint
                    .checkNow(page.context());
            long remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    deadlineNs - FrameworkClock.nanoTime());
            if (remainingMs <= 0L) {
                throw new com.microsoft.playwright.TimeoutError(
                        "waitForUiFunction timed out after " + timeoutMs + "ms: " + pageFunction);
            }
            long sliceMs = Math.min(UI_WAIT_SLICE_MS, remainingMs);
            try {
                page.waitForFunction(pageFunction, arg,
                        new Page.WaitForFunctionOptions().setTimeout(sliceMs));
                return; // 条件满足
            } catch (com.microsoft.playwright.TimeoutError e) {
                // 短窗口超时 → 回循环（先 drain 再等）；总超时由 deadline 判定
                if (FrameworkClock.nanoTime() >= deadlineNs) {
                    throw new com.microsoft.playwright.TimeoutError(
                            "waitForUiFunction timed out after " + timeoutMs + "ms: " + pageFunction, e);
                }
            }
        }
    }

    /**
     * 注销本 DSL 已注册的全部规则并清空 pending（对齐现有 RouteDsl.clear() 实例方法）。
     * 幂等；不影响其它 DSL 实例注册的规则。
     */
    public void clear() {
        for (AutoCloseable h : registered) {
            try {
                h.close();
            } catch (Exception e) {
                LOGGER.trace("[Route] clear() handle close ignored: {}", e.toString());
            }
        }
        registered.clear();
        pending.clear();
    }

    /** 只清理指定 BrowserContext 的 Route 运行时（对齐现有 RouteDsl.clear(BrowserContext)）。 */
    public static void clear(BrowserContext context) {
        if (context == null) {
            return;
        }
        RouteEngine.shutdown(context);
        WebSocketMockHandleRegistry.clearContext(context);
        WebSocketMonitorHandleRegistry.clearContext(context);
        WebSocketModifyHandleRegistry.clearContext(context);
        WebSocketDelayHandleRegistry.clearContext(context);
    }

    /** 只清理指定 Page 所属 context 的 Route 运行时（对齐现有 RouteDsl.clear(Page)）。 */
    public static void clear(Page page) {
        if (page == null) {
            return;
        }
        clear(page.context());
    }
    /**
     * 只清指定 BrowserContext 的全部 Route 规则（HTTP + WebSocket），<b>保留</b> runtime 与 Context（V2-2）。
     *
     * <p>与 {@link #clear(BrowserContext)} 的区别：{@code clear(context)} 关闭整个 runtime
     * （线程池 / 注册表条目随之一并释放，下一次注册会重建）；本方法只退役规则，runtime 与 Context
     * 都保留 —— 当同一 Context 需要复用、又要规则确定性清空时用它。</p>
     *
     * @return 本次退役的规则/句柄总数（HTTP 规则 + 已关闭的 WebSocket mock 句柄）
     */
    public static int clearRules(BrowserContext context) {
        Objects.requireNonNull(context, "context");
        return RouteEngine.clearRules(context)
                + WebSocketMockHandleRegistry.clearContext(context)
                + WebSocketMonitorHandleRegistry.clearContext(context)
                + WebSocketModifyHandleRegistry.clearContext(context)
                + WebSocketDelayHandleRegistry.clearContext(context);
    }

    /** 只清指定 Page 所属 context 的全部 Route 规则（HTTP + WebSocket），保留 runtime 与 Context（V2-2）。 */
    public static int clearRules(Page page) {
        Objects.requireNonNull(page, "page");
        return clearRules(page.context());
    }


    /** 只清全部 context 的 Route 规则（HTTP + WebSocket），保留各 runtime 与 Context（V2-2）。 */
    public static int clearRulesAll() {
        return RouteEngine.clearRulesAll()
                + WebSocketMockHandleRegistry.clearAll()
                + WebSocketMonitorHandleRegistry.clearAll()
                + WebSocketModifyHandleRegistry.clearAll()
                + WebSocketDelayHandleRegistry.clearAll();
    }

    /**
     * 全局清理全部 Route 运行时（对齐现有 RouteDsl.resetAll() 的全局语义；幂等）。
     * 无跨用例共享线程池与全局规则表，等价于关闭全部 per-context 运行时；同时逻辑注销全部 WebSocket mock 句柄。
     */
    public static void resetAll() {
        RouteEngine.shutdownAll();
        WebSocketMockHandleRegistry.clearAll();
        WebSocketMonitorHandleRegistry.clearAll();
        WebSocketModifyHandleRegistry.clearAll();
        WebSocketDelayHandleRegistry.clearAll();
    }

    // ── CAPTURE 采集消费（P1：API 信息采集）──

    /** 取走指定 BrowserContext 已采集的 API 快照（消费式；幂等——第二次调用返回空列表）。 */
    public static List<CapturedApiCall> dumpCaptured(BrowserContext context) {
        return RouteEngine.dumpCapturedApis(context);
    }

    /** 取走指定 Page 所属 context 已采集的 API 快照（消费式；幂等）。 */
    public static List<CapturedApiCall> dumpCaptured(Page page) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.dumpCapturedApis(page.context());
    }


    // ── CAPTURE 采集查看（非消费式，P1：场景收尾复核真实流量）──

    /** 查看指定 BrowserContext 已采集的 API 快照（<b>非消费式</b>；幂等；清理仍用 {@link #dumpCaptured}）。 */
    public static List<CapturedApiCall> peekCaptured(BrowserContext context) {
        return RouteEngine.peekCapturedApis(context);
    }

    /** 查看指定 Page 所属 context 已采集的 API 快照（非消费式；幂等）。 */
    public static List<CapturedApiCall> peekCaptured(Page page) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.peekCapturedApis(page.context());
    }


    // ── stop 系列（对齐现有 RouteDsl.stopX(context, urlPattern)）──
    // 只停指定 pattern 的指定能力；路由仍注册（不 unroute）；未注册/已停返回 false。
    // 在途请求（已 claim）按进入时快照完成，不被打断；重新 register 同 pattern 即恢复能力。

    public static boolean stopMock(BrowserContext context, String urlPattern) {
        return RouteEngine.stopMock(context, urlPattern);
    }

    public static boolean stopMock(Page page, String urlPattern) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.stopMock(page.context(), urlPattern);
    }

    public static boolean stopMonitor(BrowserContext context, String urlPattern) {
        return RouteEngine.stopMonitor(context, urlPattern);
    }

    public static boolean stopMonitor(Page page, String urlPattern) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.stopMonitor(page.context(), urlPattern);
    }

    public static boolean stopModify(BrowserContext context, String urlPattern) {
        return RouteEngine.stopModify(context, urlPattern);
    }

    public static boolean stopModify(Page page, String urlPattern) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.stopModify(page.context(), urlPattern);
    }

    public static boolean stopDelay(BrowserContext context, String urlPattern) {
        return RouteEngine.stopDelay(context, urlPattern);
    }

    public static boolean stopDelay(Page page, String urlPattern) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.stopDelay(page.context(), urlPattern);
    }

    public static boolean stopApi(BrowserContext context, String urlPattern) {
        return RouteEngine.stopApi(context, urlPattern);
    }

    public static boolean stopApi(Page page, String urlPattern) {
        Objects.requireNonNull(page, "page");
        return RouteEngine.stopApi(page.context(), urlPattern);
    }

    /** 开始配置一条规则。 */
    public CapabilityDsl api(String urlPattern) {
        return new CapabilityDsl(urlPattern);
    }

    /**
     * 注册本 DSL 内配置的全部规则，返回合并后的注销句柄。
     *
     * <p>每个 pattern 一个独立绑定；重复调用 register() 对同 pattern 执行覆盖语义。
     * 返回句柄 close() 幂等，可安全并发调用。</p>
     *
     * <p><b>业务层不强制持有该句柄</b>：忽略返回值时不会泄漏 —— {@code RouteRuntimeImpl}
     * 在 {@code BrowserContext.onClose} 已挂清理钩子，context 关闭即整体回收（含全部规则与驱动绑定）。
     * 被忽略的 {@link AutoCloseable} 返回值可能触发静态分析告警（如 SpotBugs
     * {@code OBL_UNSATISFIED_OBLIGATION}），若想彻底消除告警且仍保留"精准注销本批"能力，
     * 请用 {@link #session(BrowserContext)} 开启 {@link RouteSession}：连续注册、句柄自动收集、
     * 退出作用域一次性精准注销（忘记关闭也由 context 关闭兜底）。</p>
     */
    public AutoCloseable register() {
        return registerInternal();
    }

    private AutoCloseable registerInternal() {
        if (pending.isEmpty()) {
            throw new IllegalStateException("No rule configured; call api(pattern).xxx() first");
        }
        RouteRuntime runtime = RouteEngine.runtimeOf(context);
        List<AutoCloseable> handles = new ArrayList<>(pending.size());
        List<ApiSpec> specs = new ArrayList<>(pending);
        try {
            for (ApiSpec spec : specs) {
                handles.add(runtime.register(spec));
            }
        } catch (RuntimeException e) {
            for (int i = handles.size() - 1; i >= 0; i--) {
                try {
                    handles.get(i).close();
                } catch (Exception ignored) {
                    LOGGER.trace("[Route] rollback handle close ignored: {}", ignored.toString());
                }
            }
            throw e;
        }
        for (int i = 0; i < specs.size(); i++) {
            ApiSpec spec = specs.get(i);
            String detail = describeRegister(spec);
            LOGGER.info("[Route] register {} route for '{}'{}",
                    spec.capability(), spec.pattern(), detail);
            // 注册信息经报告桥接进报告"Route registrations"区（与 stdout / 网络调用分开归类）。
            // 旁路上报失败绝不波及路由主流程。
            try {
                ReportingBridgeRegistry.get().recordRouteRegistration(
                        "[Route] register " + spec.capability() + " route for '" + spec.pattern() + "'" + detail);
            } catch (Throwable ignored) {
                LOGGER.trace("[Route] registration reporting skipped: {}", ignored.toString());
            }
        }
        pending.clear();
        AutoCloseable merged = () -> {
            for (AutoCloseable h : handles) {
                try {
                    h.close();
                } catch (Exception e) {
                    // 幂等注销：单个失败不影响其它句柄
                    LOGGER.trace("[Route] handle close ignored: {}", e.toString());
                }
            }
        };
        registered.add(merged);
        return merged;
    }

    /**
     * 把一条已注册规则的「具体操作」格式化为单行可读描述（INFO 日志用），
     * 让用户一眼看到 monitor 断言 / mock 内容 / modify 改了哪些值 / delay 时长。
     * 纯展示、不影响行为；body 不截断，敏感信息统一经 {@link SensitiveDataSanitizer} 打码（与全框架一致）。
     */
    private static String describeRegister(ApiSpec spec) {
        StringBuilder d = new StringBuilder();
        appendOperation(d, spec);
        return d.toString();
    }

    /**
     * 把一次命中（请求真正触发能力）格式化为单行可读描述，供 {@code RouteDispatcher} 的逐次命中日志复用，
     * 并作为路由命中证据（{@code RouteEvidenceSink}）的<b>正文</b>写入 框架 报告。
     *
     * <p>附带 method/url 便于追溯是哪次请求触发；<b>URL 与 body 一并脱敏</b>：URL 走
     * {@link SensitiveDataSanitizer#sanitizeUrl}（命中敏感 query 键/值即整体丢弃 query，并剥离
     * {@code user:pass@} 内嵌凭据）。此前 url 是<b>原样</b>拼接的 —— 报告标题经 sink 打了码、
     * 正文却带着完整 query（含 token/otp 的端点等于漏出），且同一字符串也进日志。
     * 本方法是该 URL 的<b>唯一出口</b>，故在此收口。</p>
     */
    public static String describeCaptured(ApiSpec spec, String method, String url) {
        StringBuilder d = new StringBuilder();
        d.append(" method=").append(method)
                .append(" url=").append(SensitiveDataSanitizer.sanitizeUrl(url));
        appendOperation(d, spec);
        return d.toString();
    }

    private static void appendOperation(StringBuilder d, ApiSpec spec) {
        switch (spec.capability()) {
            case MONITOR -> {
                if (spec.expectStatus() != null) {
                    d.append(" expectStatus=").append(spec.expectStatus());
                }
                appendMap(d, "jsonPath", spec.jsonPathAssertions());
                if (spec.expectBodyContains() != null) {
                    d.append(" bodyContains=\"").append(SensitiveDataSanitizer.sanitizeBody(spec.expectBodyContains())).append('"');
                }
                if (spec.expectBodyRegex() != null) {
                    d.append(" bodyRegex=\"").append(SensitiveDataSanitizer.sanitizeBody(spec.expectBodyRegex())).append('"');
                }
                appendMap(d, "formField", spec.formFieldAssertions());
                d.append(" timeout=").append(spec.monitorTimeoutMs() / 1000).append("s");
                if (spec.autoStopOnMatch()) {
                    d.append(" autoStop(min=").append(spec.minMatches()).append(')');
                }
            }
            case MOCK -> {
                // 未声明状态码时输出 real-response 而不是裸 "null"：.mock().interceptResponse() 这类
                // "用上游真实响应"的写法本就不声明状态码，裸 null 在报告里读起来像"状态缺失/故障"。
                d.append(" status=").append(spec.mockStatus() != null ? spec.mockStatus() : "real-response");
                d.append(" intercept=").append(spec.mockIntercept());
                if (spec.mockContentType() != null) {
                    d.append(" contentType=").append(spec.mockContentType());
                }
                if (!spec.mockHeaders().isEmpty()) {
                    d.append(" headers=").append(spec.mockHeaders().keySet());
                }
                if (spec.mockBody() == null) {
                    d.append(" body=[intercepted]");
                } else {
                    d.append(" body=").append(SensitiveDataSanitizer.sanitizeBody(spec.mockBody()));
                }
                if (!spec.mockBodyOps().isEmpty()) {
                    d.append(" bodyOps=").append(spec.mockBodyOps().stream().map(op -> op.path()).toList());
                }
                if (!spec.conditionalReplacements().isEmpty()) {
                    d.append(" when=").append(spec.conditionalReplacements().stream()
                            .map(c -> c.whenPath() + "->" + c.op() + "->" + c.action().type() + ":"
                                    + c.action().path()).toList());
                }
            }
            case MODIFY_REQUEST -> {
                appendMap(d, "setHeader", spec.requestHeadersToSet());
                if (!spec.requestHeadersToRemove().isEmpty()) {
                    d.append(" removeHeader=").append(spec.requestHeadersToRemove());
                }
                if (!spec.bodyOps().isEmpty()) {
                    d.append(" bodyOps=").append(spec.bodyOps().stream()
                            .map(o -> o.type() + " " + o.path() + "="
                                    + SensitiveDataSanitizer.sanitizeBody(String.valueOf(o.value())))
                            .toList());
                }
                if (spec.modifyMethod() != null) {
                    d.append(" method=").append(spec.modifyMethod());
                }
            }
            case DELAY -> {
                boolean randomConfigured = spec.delayMinMs() > 0 || spec.delayMaxMs() > 0;
                if (randomConfigured) {
                    if (spec.delayMaxMs() > spec.delayMinMs()) {
                        d.append(" randomDelay=[").append(spec.delayMinMs() / 1000).append("s,")
                                .append(spec.delayMaxMs() / 1000).append("s]");
                    } else {
                        d.append(" delay=").append(spec.delayMinMs() / 1000).append("s");
                    }
                } else {
                    d.append(" delay=").append(spec.delayMs() / 1000).append("s");
                }
            }
            default -> { }
        }
    }

    private static void appendMap(StringBuilder d, String label, Map<String, ?> map) {
        if (map == null || map.isEmpty()) {
            return;
        }
        d.append(' ').append(label).append('=').append(map.entrySet().stream()
                .map(e -> e.getKey() + "=" + SensitiveDataSanitizer.sanitizeBody(String.valueOf(e.getValue())))
                .toList());
    }

    /**
     * 级联结束统一提交（对齐现有 RouteDsl 的 {@code .done() ... .start()} 语法）。
     *
     * <p>等价于 {@link #register()}：把此前所有 {@code done()} 累积的规则一次性注册，
     * 返回合并后的注销句柄（{@link AutoCloseable}）。规则生命周期随所属 Context 关闭而清理
     * （与现有 RouteDsl.start() 语义一致）；若需精确注销单条 / 整组规则，请用本句柄 {@code close()}。
     *
     * <p><b>API 契约（二进制兼容）</b>：本方法返回 {@link AutoCloseable}，与 {@link #register()}
     * 完全一致 —— 下游已编译产物（如 test-automation 的 {@code .start();} 语句及持有句柄的用法）
     * 不因签名变化而触发 {@code NoSuchMethodError}。
     *
     * <p>时序与并发：{@code done()} 只做内存累积（无注册、无跨线程可见状态）；
     * {@code start()} 复用 {@link #register()} 路径（逐条 CAS 线性化注册），
     * 与并发注册 / stop 系列无竞态。
     */
    public AutoCloseable start() {
        return registerInternal();
    }

    /** 当前已声明未提交的规则数（级联调试用）。 */
    public int pendingCount() {
        return pending.size();
    }

    /** 能力选择器：monitor / mock / modifyRequest / delay。匹配条件可在能力选择前或后配置。 */
    public final class CapabilityDsl {
        private final String urlPattern;
        private final List<java.util.function.Consumer<ApiSpec.Builder>> conditions = new ArrayList<>();

        private CapabilityDsl(String urlPattern) {
            this.urlPattern = urlPattern;
        }

        private CapabilityDsl with(java.util.function.Consumer<ApiSpec.Builder> c) {
            conditions.add(c);
            return this;
        }

        // ── 匹配条件（对齐现有 RouteDsl：api(pattern).matchMethod(...).mock()...）──

        public CapabilityDsl matchMethod(String method) {
            return with(b -> b.matchMethod(method));
        }

        public CapabilityDsl resourceType(String types) {
            return with(b -> b.resourceTypes(types));
        }

        public CapabilityDsl onlyXhr() {
            return with(ApiSpec.Builder::onlyXhr);
        }

        public CapabilityDsl onlyFetch() {
            return with(ApiSpec.Builder::onlyFetch);
        }

        public CapabilityDsl onlyApi() {
            return with(ApiSpec.Builder::onlyApi);
        }

        public CapabilityDsl matchHeader(String key, String value) {
            return with(b -> b.matchHeader(key, value));
        }

        public CapabilityDsl matchQuery(String key, String value) {
            return with(b -> b.matchQuery(key, value));
        }

        public CapabilityDsl matchBodyRegex(String regex) {
            return with(b -> b.matchBodyRegex(regex));
        }

        public CapabilityDsl matchContentType(String contentType) {
            return with(b -> b.matchContentType(contentType));
        }

        public CapabilityDsl matchReferrer(String referrer) {
            return with(b -> b.matchReferrer(referrer));
        }

        public CapabilityDsl matchOrigin(String origin) {
            return with(b -> b.matchOrigin(origin));
        }

        public CapabilityDsl matchFrameUrl(String frameUrl) {
            return with(b -> b.matchFrameUrl(frameUrl));
        }

        public CapabilityDsl onlyMainFrame(boolean onlyMainFrame) {
            return with(b -> b.onlyMainFrame(onlyMainFrame));
        }

        public CapabilityDsl allowAllFrames() {
            return with(ApiSpec.Builder::allowAllFrames);
        }

        public CapabilityDsl onlyApiCall(boolean apiOnly) {
            return with(b -> b.onlyApiCall(apiOnly));
        }

        public CapabilityDsl allowAllRequests() {
            return with(ApiSpec.Builder::allowAllRequests);
        }

        private ApiSpec.Builder newBuilder(RouteCapability capability) {
            ApiSpec.Builder b = ApiSpec.builder(urlPattern, capability);
            for (java.util.function.Consumer<ApiSpec.Builder> c : conditions) {
                c.accept(b);
            }
            return b;
        }

        public MonitorDsl monitor() {
            return new MonitorDsl(newBuilder(RouteCapability.MONITOR));
        }

        public MockDsl mock() {
            return new MockDsl(newBuilder(RouteCapability.MOCK));
        }

        public ModifyDsl modifyRequest() {
            return new ModifyDsl(newBuilder(RouteCapability.MODIFY_REQUEST));
        }

        /**
         * 延迟 N 秒后放行（对齐现有 RouteDsl 的 {@code api(p).delay(secs)} 语义，单位为秒）。
         *
         * <p>返回 {@link DelayDsl}：可链式 {@code randomDelay(min,max)} / 匹配条件 /
         * {@code timeout} / {@code minMatches} / {@code times}，最后 {@code done().start()} 统一提交。
         * 与 MOCK / MODIFY 不同，DELAY 不拦截响应（resume 放行原始请求），fail-open。
         */
        public DelayDsl delay(long delaySecs) {
            if (delaySecs < 0) {
                throw new IllegalArgumentException("delaySecs must be >= 0, got: " + delaySecs);
            }
            return new DelayDsl(newBuilder(RouteCapability.DELAY)
                    .delayMs(Math.multiplyExact(delaySecs, 1000L)));
        }

        /**
         * 结束当前段（未选能力）——对齐现有 RouteDsl 的「api(p).done()」自动启用
         * collect-only MONITOR 语义（老版：type=MONITOR 但未调 monitor() 时自动启用监控能力位）。
         * 仅累积不注册，由根 start()/register() 统一提交。
         */
        @SuppressFBWarnings("EI_EXPOSE_REP")
        public RouteDsl done() {
            pending.add(newBuilder(RouteCapability.MONITOR).build());
            return RouteDsl.this;
        }
    }

    // 注：CapabilityDsl.done() 返回 RouteDsl.this 是级联 DSL 的固有契约（回到父构建器），
    // 该内部表示暴露属有意设计，故显式抑制 EI_EXPOSE_REP。

    /**
     * 匹配条件基类 —— 对 MONITOR / MOCK / MODIFY_REQUEST 统一生效。
     *
     * <p>语义对齐现有 {@code RouteDsl}：method 精确、query/header 精确且同时满足、
     * contentType/referrer/origin/frameUrl 包含匹配、bodyRegex 为 Java 正则。
     * 条件不满足的请求不进入本规则，走 fallback 落到下一个匹配 pattern（不破坏其它规则）。
     */
    public abstract class BaseMatchDsl<T extends BaseMatchDsl<T>> {
        protected final ApiSpec.Builder b;

        protected BaseMatchDsl(ApiSpec.Builder b) {
            this.b = b;
        }

        @SuppressWarnings("unchecked")
        protected T self() {
            return (T) this;
        }

        /** 精确匹配 HTTP Method（忽略大小写，如 "GET" / "POST"）。 */
        public T matchMethod(String method) {
            b.matchMethod(method);
            return self();
        }

        /** 匹配资源类型（逗号分隔，如 "xhr,fetch"）。 */
        public T resourceType(String types) {
            b.resourceTypes(types);
            return self();
        }

        /** 仅匹配 XHR 请求。 */
        public T onlyXhr() {
            b.resourceTypes("xhr");
            return self();
        }

        /** 仅匹配 Fetch 请求。 */
        public T onlyFetch() {
            b.resourceTypes("fetch");
            return self();
        }

        /** 仅匹配 API 调用（xhr + fetch）。 */
        public T onlyApi() {
            b.resourceTypes("xhr,fetch");
            return self();
        }

        /** 添加请求头精确匹配条件（全部同时满足）。 */
        public T matchHeader(String key, String value) {
            b.matchHeader(key, value);
            return self();
        }

        /** 添加 Query 参数精确匹配条件（全部同时满足）。 */
        public T matchQuery(String key, String value) {
            b.matchQuery(key, value);
            return self();
        }

        /** 请求体 Java 正则匹配（仅对 POST/PUT 有 body 的请求生效）。 */
        public T matchBodyRegex(String regex) {
            b.matchBodyRegex(regex);
            return self();
        }

        /** Content-Type 包含匹配（如 "json" 匹配 application/json;charset=UTF-8）。 */
        public T matchContentType(String contentType) {
            b.matchContentType(contentType);
            return self();
        }

        /** Referrer 包含匹配。 */
        public T matchReferrer(String referrer) {
            b.matchReferrer(referrer);
            return self();
        }

        /** Origin 包含匹配。 */
        public T matchOrigin(String origin) {
            b.matchOrigin(origin);
            return self();
        }

        /** 发起请求的 Frame URL 包含匹配。 */
        public T matchFrameUrl(String frameUrl) {
            b.matchFrameUrl(frameUrl);
            return self();
        }

        /** 是否仅匹配主 Frame 请求（默认 true，跳过 iframe/worker）。 */
        public T onlyMainFrame(boolean onlyMainFrame) {
            b.onlyMainFrame(onlyMainFrame);
            return self();
        }

        /** 允许匹配所有 Frame（包括 iframe/worker）。 */
        public T allowAllFrames() {
            b.onlyMainFrame(false);
            return self();
        }

        /**
         * 是否仅匹配 API 调用。
         * true 时跳过导航请求；未显式设置 resourceType 则只匹配 xhr/fetch。
         */
        public T onlyApiCall(boolean apiOnly) {
            b.onlyApiCall(apiOnly);
            return self();
        }

        /** 允许匹配所有类型请求（含导航、静态资源、iframe）。 */
        public T allowAllRequests() {
            b.onlyApiCall(false);
            b.onlyMainFrame(false);
            return self();
        }

        // ── CAPTURE（横切采集，与能力正交；对 monitor/mock/modifyRequest/delay 统一生效）──

        /**
         * 开启该 pattern 的 API 信息采集（请求/响应快照；经 RouteDsl.dumpCaptured 消费）。
         *
         * <p><b>在 {@code .monitor()} 段默认已开启</b>（连同响应体），业务层无需再调用本方法；
         * 本方法保留给 {@code .mock()} / {@code .modifyRequest()} / {@code .delay()} 段，
         * 用于让"非 MONITOR 主渠道"的规则也参与采集。
         *
         * <p>capture 是横切观测：不参与终结所有权、不改变请求流，与 mock/modify/delay/monitor
         * 能力共存无竞态——同一请求同时被能力处理与被采集。
         *
         * <p><b>响应侧不订阅 {@code context.onResponse}</b>（该订阅是驱动侧
         * {@code Object doesn't exist: response@…} 竞态的唯一触发源，已被刻意移除）：由
         * {@code RouteRuntimeImpl} 在 route 分发入口持 {@code Request} 有界轮询
         * {@code Request#existingResponse()} 配对后投递，响应体在轮询线程<b>就地</b>快照
         * （{@code Response.body()} 是协议调用，必须趁句柄存活时读）。
         */
        public T capture() {
            b.capture(true);
            return self();
        }

        /**
         * 显式开关采集（{@code .monitor()} 段默认 {@code true}；{@code false} 可关闭，
         * 例如只想做断言而不采集响应体）。
         */
        public T capture(boolean enable) {
            b.capture(enable);
            return self();
        }

        /**
         * 是否采集响应体（{@code .monitor()} 段默认 {@code true}；{@code false} 可关闭）。
         * 开启后整份保留响应体、不截断（{@code captureBodyLimitBytes} 不参与截断）。
         */
        public T captureBody(boolean enable) {
            b.captureBody(enable);
            return self();
        }

        /**
         * 响应体采集上限配置位（字节）。当前运行时整份保留响应体，本参数仅保留配置兼容、不参与截断。
         */
        public T captureBodyLimitBytes(int limitBytes) {
            b.captureBodyLimitBytes(limitBytes);
            return self();
        }

        /**
         * 结束当前规则段并返回级联根（对齐现有 RouteDsl 的 done() 语法）。
         *
         * <p>仅将本段规则累积到 pending（不注册、不触达运行时），由根的
         * {@code start()} 统一提交。规则校验（如 MOCK intercept 与静态 body 互斥）
         * 在 done() 即 fail-fast，早于注册暴露配置错误。
         */
        @SuppressFBWarnings("EI_EXPOSE_REP")
        public RouteDsl done() {
            RouteDsl.this.pending.add(b.build());
            return RouteDsl.this;
        }

        // ===== 自动停止控制（对齐现有 RouteDsl BaseApiDsl）=====

        /** MONITOR 专属边界：其余能力位不得静默忽略监控停止参数。 */
        private void requireMonitor(String option) {
            if (b.capability() != RouteCapability.MONITOR) {
                throw new IllegalStateException(option + " is only supported on .monitor() rules");
            }
        }

        /**
         * 设置监控断言超时（秒；0=永不超时）。对齐现有 RouteDsl.timeout(long)（老版单位为秒）；
         * 毫秒入口为 {@link MonitorDsl#timeoutMs(long)}。仅 MONITOR 支持，其余能力位 fail-fast。
         */
        public T timeout(long timeoutSecs) {
            requireMonitor("timeout");
            if (timeoutSecs < 0) {
                throw new IllegalArgumentException("timeout must be >= 0, got: " + timeoutSecs);
            }
            b.monitorTimeoutMs(Math.multiplyExact(timeoutSecs, 1000L));
            return self();
        }

        /** 设置最小匹配次数（配合 autoStopOnMatch；默认 1）。仅 MONITOR 支持，其余能力位 fail-fast。 */
        public T minMatches(int minMatches) {
            requireMonitor("minMatches");
            b.minMatches(minMatches);
            return self();
        }

        /** 目标匹配后是否自动停止监控（默认 false=持续，直到显式 stopMonitor/stopApi）。仅 MONITOR 支持。 */
        public T autoStopOnMatch(boolean autoStopOnMatch) {
            requireMonitor("autoStopOnMatch");
            b.autoStopOnMatch(autoStopOnMatch);
            return self();
        }
    }

    /** MONITOR 配置。 */
    public final class MonitorDsl extends BaseMatchDsl<MonitorDsl> {

        private MonitorDsl(ApiSpec.Builder b) {
            super(b);
            // 默认即采集（记录 + 响应体）：业务层只写 .monitor() 就会被采集，不必再写
            // .capture().captureBody(true)。需要关闭时用 .capture(false) / .captureBody(false)；
            // 响应体整份保留、不截断；captureBodyLimitBytes(n) 仅保留配置位，不控制体积。
            // 该默认同时让"纯观测规则"（无断言字段）成为活跃能力位（dispatcher 的 hasCapture），
            // 故 .api(p).monitor().done() 也照常拦到该请求并记录，而不会因"无能力位"被跳过。
            // 标记为"隐式"：随 MONITOR 能力停止而失效（stopMonitor 即停止观测，不残留采集）。
            b.captureByMonitorDefault();
            b.captureBody(true);
        }

        public MonitorDsl expectStatus(int status) {
            b.expectStatus(status);
            return this;
        }

        /**
         * 添加 JSONPath 断言（值类型自动推断：Number 按数值比较，其余 equals）。
         * 仅适用于 JSON 响应体；非 JSON 响应 → 明确的 not-applicable 失败明细。
         * 响应体读取与断言在 IO 线程执行，事件线程零阻塞。
         */
        public MonitorDsl expectJsonPath(String jsonPath, Object expectedValue) {
            b.expectJsonPath(jsonPath, expectedValue);
            return this;
        }

        /**
         * 任意文本响应体包含匹配（XML / HTML / 纯文本 / 表单均可用）。
         * 非文本响应（二进制等）→ 明确的 not-applicable 失败明细。
         */
        public MonitorDsl expectBodyContains(String substring) {
            b.expectBodyContains(substring);
            return this;
        }

        /** 任意文本响应体正则匹配（Java 正则，find 语义）。 */
        public MonitorDsl expectBodyRegex(String regex) {
            b.expectBodyRegex(regex);
            return this;
        }

        /**
         * 表单字段断言（application/x-www-form-urlencoded 响应）。
         * 字段值集合须包含期望值（精确匹配，允许重复键）。
         */
        public MonitorDsl expectFormField(String key, String value) {
            b.expectFormField(key, value);
            return this;
        }

        public MonitorDsl timeoutMs(long timeoutMs) {
            b.monitorTimeoutMs(timeoutMs);
            return this;
        }

        /** 是否记录请求/响应信息（对齐现有 RouteDsl.record；默认 true）。 */
        public MonitorDsl record(boolean enable) {
            b.record(enable);
            return this;
        }

        public MonitorDsl times(int times) {
            b.times(times);
            return this;
        }

        public AutoCloseable register() {
            pending.add(b.build());
            return RouteDsl.this.register();
        }
    }

    /** MOCK 配置。 */
    public final class MockDsl extends BaseMatchDsl<MockDsl> {

        private MockDsl(ApiSpec.Builder b) {
            super(b);
        }

        public MockDsl status(int status) {
            b.mockStatus(status);
            return this;
        }


        public MockDsl body(String body) {
            b.mockBody(body);
            b.mockBodyBytes(null);   // 两通道"后写生效"：避免与字节体同时存在而触发 build 的互斥校验
            return this;
        }

        /** 对齐现有 RouteDsl.mockBody(String)。 */
        public MockDsl mockBody(String body) {
            return body(body);
        }

        /**
         * 二进制 Mock 响应体（对齐现有 RouteDsl.mockBody(byte[])）。
         *
         * <p><b>字节保真</b>：直接走 {@code ApiSpec.mockBodyBytes} 通道，由 Playwright 的
         * {@code FulfillOptions.setBodyBytes} 交付原始字节，<b>不再经受 UTF-8 字符串往返</b> ——
         * 图片 / protobuf / gzip 等非文本体不再损坏（历史实现会损坏）。
         * 与 {@link #mockBody(String)} 互为"后写生效"（本方法会清掉字符串体，反之亦然）。
         */
        public MockDsl mockBody(byte[] bodyBytes) {
            Objects.requireNonNull(bodyBytes, "bodyBytes");
            b.mockBody(null);
            b.mockBodyBytes(bodyBytes);
            return this;
        }


        public MockDsl contentType(String contentType) {
            b.mockContentType(contentType);
            return this;
        }

        /**
         * 用一条<b>采集记录</b>作为 Mock 响应 —— 采集到回放的桥（<b>注册期即时快照</b>）。
         *
         * <p><b>为什么必须即时快照</b>：采集体由 {@code CaptureSink} 拥有，{@code reset()} 或
         * history 驱逐时会 {@code close()} 载体（文件型即删除临时文件，见 {@code CapturedBody} 契约）。
         * 若本方法只留存载体/临时文件引用，回放将读到已删文件（FILE 档抛异常）或脏读（MEMORY/GZIP 档
         * 静默返回）—— 故这里在注册期就把状态码、响应头、内容类型、响应体<b>文字</b>拷入本 Mock 规格。
         *
         * <p>文本口径复用 {@code responseBody()}（由内容类型决定字符集、无内容类型回落 UTF-8，
         * 且载体已解码缓存）；二进制<b>保真</b>通道（{@code byte[]}）另有一批，本方法先覆盖
         * 常见 JSON/文本回放。
         *
         * @param captured 采集记录（非 null）
         * @return 本 DSL（链式）
         */
        public MockDsl fromCaptured(CapturedApiCall captured) {
            Objects.requireNonNull(captured, "captured");
            com.hsbc.cmb.hk.dbb.automation.framework.route.monitor.CapturedBody carrier = captured.body();
            if (carrier != null && !carrier.isTextual()) {
                // 非文本体：走字节保真通道（文本通道会因 UTF-8 往返损坏二进制）
                return capturedSnapshot(captured.responseStatus(), captured.responseHeaders(),
                        captured.contentType(), null, carrier.readAll());
            }
            // 文本体 / 无载体（派发链证据）：沿用文本通道，避免额外解出整份字节
            return capturedSnapshot(captured.responseStatus(), captured.responseHeaders(),
                    captured.contentType(), captured.responseBody(), null);
        }

        /**
         * {@link #fromCaptured(CapturedApiCall)} 的门面版本（供经 SPI 查询得到的只读视图使用）。
         *
         * @param captured 采集视图（非 null）
         * @return 本 DSL（链式）
         */
        public MockDsl fromCaptured(
                com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView captured) {
            Objects.requireNonNull(captured, "captured");
            return capturedSnapshot(captured.responseStatus(), captured.responseHeaders(),
                    captured.contentType(), captured.responseBody(), null);
        }

        /** 把采集到的响应要素即时写入本 Mock 规格（局部变量即快照，不留存任何采集侧引用）。 */
        private MockDsl capturedSnapshot(Integer status, Map<String, String> headers,
                                          String contentType, String body, byte[] bodyBytes) {
            if (status != null) {
                b.mockStatus(status);
            }
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        header(e.getKey(), e.getValue());
                    }
                }
            }
            if (contentType != null) {
                b.mockContentType(contentType);
            }
            if (bodyBytes != null) {
                b.mockBody(null);
                b.mockBodyBytes(bodyBytes);      // 字节保真：非文本/二进制体逐字节回放
            } else if (body != null) {
                b.mockBodyBytes(null);           // 两通道"后写生效"，避免触发 build 的互斥校验
                b.mockBody(body);
            }
            return this;
        }

        /**
         * 从 classpath 资源读取响应体模板（注册时读取，失败快速失败）。
         * 可链式 {@link #replaceField(String, Object)} 做字段覆盖（纯静态，不访问真实服务器）。
         *
         * <p><b>空白路径必须立刻失败</b>（2026-10-22 用户要求：避免静默失效）：
         * {@code null} / {@code ""} / {@code "   "} 直接抛 {@link IllegalArgumentException}，
         * 而不是让 {@code getResourceAsStream("")} 返回 {@code null} 后只报一句
         * {@code "classpath resource not found: "} —— 那种报讯分不清"配了空串"与"资源放错目录"，
         * 排查时极易误判，且历史上出现过因路径为空导致 mock 体悄悄退化的案例。
         */
        public MockDsl mockBodyFromFile(String classpathResource) {
            if (classpathResource == null || classpathResource.isBlank()) {
                throw new IllegalArgumentException(
                        "classpathResource must not be null/blank (got: [" + classpathResource + "]); "
                                + "pass a classpath resource path such as \"mocks/login-template.json\"");
            }
            try (java.io.InputStream in = Thread.currentThread().getContextClassLoader()
                    .getResourceAsStream(classpathResource)) {
                if (in == null) {
                    throw new IllegalArgumentException("classpath resource not found: " + classpathResource);
                }
                b.mockBody(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                // 文件模板按 JSON 处理（对齐现有 RouteDsl.mockBodyFromFile 语义）；
                // 用户随后显式 contentType(...) 可覆盖（Builder 后写生效）。
                b.mockContentType("application/json");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException("failed to read classpath resource: " + classpathResource, e);
            }
            return this;
        }

        /**
         * 从 classpath 资源读取 Mock 响应体并按字段映射批量替换后返回（对齐现有 RouteDsl
         * {@code mockBodyFromFile(String, Map)}；纯静态，不访问真实服务器）。
         * 等价于 {@code mockBodyFromFile(file).replaceFields(fieldOverrides)}。
         */
        public MockDsl mockBodyFromFile(String classpathResource, Map<String, Object> fieldOverrides) {
            mockBodyFromFile(classpathResource);
            if (fieldOverrides != null && !fieldOverrides.isEmpty()) {
                replaceFields(fieldOverrides);
            }
            return this;
        }

        public MockDsl header(String name, String value) {
            b.mockHeader(name, value);
            return this;
        }


        /**
         * 拦截真实响应（fetch 后按需字段替换再返回前端）。
         * 与静态 body/status/header 互斥（build 时校验）。
         */
        public MockDsl interceptResponse() {
            b.mockIntercept(true);
            return this;
        }

        /**
         * 字段替换（内容类型感知）：JSON→JSONPath、XML→XPath、表单→字段键、文本→字面串。
         * 可作用于 intercept 后的真实响应，也可作用于 mockBodyFromFile 的静态体。
         */
        public MockDsl mockReplaceField(String path, Object value) {
            b.mockReplacement(path, value);
            return this;
        }

        /** {@link #mockReplaceField(String, Object)} 别名。 */
        public MockDsl replaceField(String path, Object value) {
            return mockReplaceField(path, value);
        }

        /** 向响应 JSON 数组追加元素（或向表单追加字段）；仅适用于 JSON / 表单响应。 */
        public MockDsl addField(String path, Object value) {
            b.mockAdd(path, value);
            return this;
        }

        /** 删除响应 JSON 路径（数组元素或对象字段）或表单字段；仅适用于 JSON / 表单响应。 */
        public MockDsl removeField(String path) {
            b.mockRemove(path);
            return this;
        }

        private MockDsl replaceFields(Map<String, Object> replacements) {
            b.mockReplacements(replacements);
            return this;
        }

        /**
         * 条件响应体操作入口：通过语句选择条件，不需要手写操作符字符串。
         *
         * <pre>{@code
         * .when("$.users[0].status").is("ACTIVE").thenSet("$.users[0].vip", true)
         * .when("$.users[0].tags").notContains("blocked").thenRemove("$.users[1]")
         * .when("$.users").exists().thenAdd("$", Map.of("id", 9))
         * }</pre>
         *
         * <p>仅 JSON 响应生效。
         */
        public WhenStep when(String whenJsonPath) {
            return new WhenStep(whenJsonPath);
        }

        /** {@code when(path)} 后的条件选择步骤。 */
        public final class WhenStep {
            private final String whenJsonPath;

            private WhenStep(String whenJsonPath) {
                if (whenJsonPath == null || whenJsonPath.isBlank()) {
                    throw new IllegalArgumentException("whenJsonPath must not be blank");
                }
                this.whenJsonPath = whenJsonPath;
            }

            /** 实际值等于期望值（Number 按数值比较）。 */
            public ThenStep is(Object expected) {
                return then(ConditionalField.ConditionOp.EQUALS, expected);
            }

            /** 实际值不等于期望值（Number 按数值比较）。 */
            public ThenStep isNot(Object expected) {
                return then(ConditionalField.ConditionOp.NOT_EQUALS, expected);
            }

            /** 字符串包含期望子串，或集合包含期望元素。 */
            public ThenStep contains(Object expected) {
                return then(ConditionalField.ConditionOp.CONTAINS, expected);
            }

            /** 字符串不包含期望子串，或集合不包含期望元素。 */
            public ThenStep notContains(Object expected) {
                return then(ConditionalField.ConditionOp.NOT_CONTAINS, expected);
            }

            /** 字符串完整匹配正则（Java {@link String#matches} 语义）。 */
            public ThenStep matches(String regex) {
                return then(ConditionalField.ConditionOp.REGEX, regex);
            }

            /** 路径存在且值非 null。 */
            public ThenStep exists() {
                return then(ConditionalField.ConditionOp.EXISTS, null);
            }

            /** 路径不存在或值为 null。 */
            public ThenStep notExists() {
                return then(ConditionalField.ConditionOp.NOT_EXISTS, null);
            }

            public ThenStep gt(Number expected) {
                return then(ConditionalField.ConditionOp.GT, expected);
            }

            public ThenStep gte(Number expected) {
                return then(ConditionalField.ConditionOp.GTE, expected);
            }

            public ThenStep lt(Number expected) {
                return then(ConditionalField.ConditionOp.LT, expected);
            }

            public ThenStep lte(Number expected) {
                return then(ConditionalField.ConditionOp.LTE, expected);
            }

            private ThenStep then(ConditionalField.ConditionOp op, Object expected) {
                return new ThenStep(whenJsonPath, op, expected);
            }
        }

        /** 条件满足后的目标操作步骤（SET / ADD / REMOVE）。 */
        public final class ThenStep {
            private final String whenJsonPath;
            private final ConditionalField.ConditionOp op;
            private final Object expected;

            private ThenStep(String whenJsonPath, ConditionalField.ConditionOp op, Object expected) {
                this.whenJsonPath = whenJsonPath;
                this.op = op;
                this.expected = expected;
            }

            /** 条件满足时设置目标路径的值。 */
            public MockDsl thenSet(String thenPath, Object value) {
                return addAction(new BodyOp(BodyOp.BodyOpType.SET, thenPath, value));
            }

            /** 条件满足时向目标 JSON 数组追加值（或向表单追加字段）。 */
            public MockDsl thenAdd(String thenPath, Object value) {
                return addAction(new BodyOp(BodyOp.BodyOpType.ADD, thenPath, value));
            }

            /** 条件满足时删除目标 JSON 路径（数组元素/对象字段）或表单字段。 */
            public MockDsl thenRemove(String thenPath) {
                return addAction(new BodyOp(BodyOp.BodyOpType.REMOVE, thenPath, null));
            }

            private MockDsl addAction(BodyOp action) {
                b.conditionalReplacement(new ConditionalField(whenJsonPath, op, expected, action));
                return MockDsl.this;
            }
        }

        public MockDsl times(int times) {
            b.times(times);
            return this;
        }

        public AutoCloseable register() {
            pending.add(b.build());
            return RouteDsl.this.register();
        }
    }

    /** MODIFY_REQUEST 配置。 */
    public final class ModifyDsl extends BaseMatchDsl<ModifyDsl> {

        private ModifyDsl(ApiSpec.Builder b) {
            super(b);
        }

        public ModifyDsl setRequestHeader(String name, String value) {
            b.setRequestHeader(name, value);
            return this;
        }


        /** 修改请求 HTTP 方法（对齐现有 RouteDsl.modifyMethod；resume 不支持改 method，运行时走 fetch+fulfill）。 */
        public ModifyDsl modifyMethod(String method) {
            b.modifyMethod(method);
            return this;
        }

        public ModifyDsl removeRequestHeader(String name) {
            b.removeRequestHeader(name);
            return this;
        }

        /**
         * 请求体字段设置（JSONPath：存在更新 / 缺失按路径创建）。
         * body 级修改在 IO 线程执行，事件线程零阻塞。
         */
        public ModifyDsl modifyRequestBody(String jsonPath, Object value) {
            b.bodySet(jsonPath, value);
            return this;
        }

        /** 请求体数组追加（JSONPath）。 */
        public ModifyDsl addRequestBodyField(String jsonPath, Object value) {
            b.bodyAdd(jsonPath, value);
            return this;
        }

        /** 请求体字段删除（JSONPath）。 */
        public ModifyDsl removeRequestBodyField(String jsonPath) {
            b.bodyRemove(jsonPath);
            return this;
        }

        /** 表单字段设置（application/x-www-form-urlencoded；键不存在则追加）。 */
        public ModifyDsl modifyFormField(String key, String value) {
            // 与 modifyRequestBody 共用同一 bodySet 语义：RequestBodyModifier 按 Content-Type 路由 JSON / 表单。
            return modifyRequestBody(key, value);
        }

        public ModifyDsl times(int times) {
            b.times(times);
            return this;
        }

        public AutoCloseable register() {
            pending.add(b.build());
            return RouteDsl.this.register();
        }
    }

    /** DELAY 配置（对齐现有 RouteDsl.DelayApiDsl：done() 提交，randomDelay 切换随机模式）。 */
    public final class DelayDsl extends BaseMatchDsl<DelayDsl> {

        private DelayDsl(ApiSpec.Builder b) {
            super(b);
        }

        /** 更新延迟时长（秒）。 */
        public DelayDsl delay(long delaySecs) {
            if (delaySecs < 0) {
                throw new IllegalArgumentException("delaySecs must be >= 0, got: " + delaySecs);
            }
            b.delayMs(Math.multiplyExact(delaySecs, 1000L));
            return this;
        }

        /** 启用随机延迟（秒）：每次请求在 [minSecs, maxSecs] 内随机取值（覆盖固定值）。 */
        public DelayDsl randomDelay(long minSecs, long maxSecs) {
            b.randomDelayMs(Math.multiplyExact(minSecs, 1000L), Math.multiplyExact(maxSecs, 1000L));
            return this;
        }
    }
}
