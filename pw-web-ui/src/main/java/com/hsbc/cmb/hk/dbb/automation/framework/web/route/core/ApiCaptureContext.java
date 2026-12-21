package com.hsbc.cmb.hk.dbb.automation.framework.web.route.core;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQuery;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQueryRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CaptureStage;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.RequestOriginView;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 业务读取 API 采集信息的门面 —— 与 master 分支同名同调用形态：
 *
 * <pre>{@code
 * var calls = ApiCaptureContext.getCurrent().getAllApiCalls();
 * var last  = ApiCaptureContext.getCurrent().getLastApiCall("/api/login");
 * var body  = ApiCaptureContext.getCurrent().getStoredResponse("/api/login");
 * var mocks = ApiCaptureContext.getCurrent().getCallsByChannel("MOCK");
 * }</pre>
 *
 * <p><b>与 master 的关键差别（也是"并行不互相污染"的保证）</b>：master 的 {@code getCurrent()} 返回
 * <b>全局静态单例</b>，场景开始/收尾各自 reset/remove 同一实例，并行下会清掉并存用例的数据；
 * 本实现的 {@code getCurrent()} 只是门面，每次查询都按<b>当前线程的 BrowserContext</b>解析数据
 * （经 {@code PlaywrightManager.getContext()} 取上下文，再交给 pw-core 的 SPI），因此隔离维度 = Context，
 * 并行天然安全。
 *
 * <p>本类只依赖 pw-core 的 SPI、同模块的 {@code PlaywrightManager} 与 Playwright 的 Page/Response API，
 * <b>不依赖 pw-route</b>（pw-web-ui 的模块边界）；pw-route 不在 classpath 时各查询方法安全返回空结果。
 *
 * <p>公开 API 保持面向业务的简单形态：
 * <ul>
 *   <li>查询：{@link #getAllApiCalls()} / {@link #getLastApiCall(String)} /
 *       {@link #getStoredResponse(String)} 等快照方法（非消费式）；</li>
 *   <li>等待：{@link #waitForApiResponse(String, Runnable, long)} 基于 Playwright
 *       {@code Page.waitForResponse} 事件等待真实响应，不依赖轮询采集历史。</li>
 * </ul>
 */
public final class ApiCaptureContext {

    /** 无状态门面：单例即可（真正的数据按 Context 维度存放）。 */
    private static final ApiCaptureContext CURRENT = new ApiCaptureContext();

    private ApiCaptureContext() {
    }

    /** 取当前用例的采集门面（与 master 同调用形态）。 */
    public static ApiCaptureContext getCurrent() {
        return CURRENT;
    }

    /** SPI 实现；pw-route 不在 classpath 时为 null，各方法据此降级为空结果。 */
    private static ApiCaptureQuery query() {
        return ApiCaptureQueryRegistry.get();
    }

    /** 当前线程的 BrowserContext（可能为 null：未创建上下文时）。 */
    private static Object context() {
        return PlaywrightManager.getContext();
    }

    // ---- 查询 ----

    /** 全部采集记录。 */
    public List<CapturedApiCallView> getAllApiCalls() {
        ApiCaptureQuery q = query();
        return q == null ? List.of() : q.getAllApiCalls(context());
    }

    /** 每个 endpoint 的最近一次记录（做"最终态"断言用）。 */
    public List<CapturedApiCallView> getAllLastApiCalls() {
        ApiCaptureQuery q = query();
        return q == null ? List.of() : q.getAllLastApiCalls(context());
    }

    /** 指定 endpoint 的最近一次记录；无则 null。 */
    public CapturedApiCallView getLastApiCall(String endpoint) {
        ApiCaptureQuery q = query();
        return q == null ? null : q.getLastApiCall(context(), endpoint);
    }

    /**
     * 指定 endpoint 最近一次调用的响应体（老版 {@code getStoredResponse} 的向后兼容入口）。
     *
     * <p>当前采集层已统一收敛为 {@link CapturedApiCallView} 一条记录，故此处等价于
     * {@code getLastApiCall(endpoint).responseBody()}：按当前线程 BrowserContext 隔离，
     * endpoint 匹配口径（pattern 精确匹配 / URL 前缀）与 {@link #getLastApiCall(String)} 完全一致。
     *
     * <p><b>何时返回 null（非缺陷）</b>：
     * <ol>
     *   <li>该 endpoint 没有<b>被采集且已物化</b>的记录：默认只采集 MONITOR 主渠道规则，
     *       其余渠道需显式 {@code .capture()} 或 {@code route.capture.all.type=true}；</li>
     *   <li>响应体目前尚未物化 —— 业务只读查询<b>只返回已物化记录</b>，本方法为即时查询、不等待；
     *       需要等待响应请用 {@link #waitForApiResponse(String, Runnable, long)}；</li>
     *   <li>规则显式 {@code .captureBody(false)}：记录已物化、对业务可见，但按配置不读体，
     *       故 {@code responseBody()} 为 null；</li>
     *   <li>3xx 重定向 / SSE 流式 / 句柄回收 / 读取失败 / 超时：记录停在未物化阶段，
     *       <b>不进入业务只读查询</b>（原因仍写入日志与路由证据，可经诊断通道查看）；</li>
     *   <li>pw-route 不在 classpath（SPI 缺席）——安全降级，不抛异常。</li>
     * </ol>
     */
    public String getStoredResponse(String endpoint) {
        CapturedApiCallView last = getLastApiCall(endpoint);
        return last == null ? null : last.responseBody();
    }

    /** 指定 URL 的全部记录。 */
    public List<CapturedApiCallView> getCallsByUrl(String url) {
        ApiCaptureQuery q = query();
        return q == null ? List.of() : q.getCallsByUrl(context(), url);
    }

    /** 指定渠道的全部记录（MOCK / MODIFY / MONITOR / DELAY，大小写不敏感）。 */
    public List<CapturedApiCallView> getCallsByChannel(String channel) {
        ApiCaptureQuery q = query();
        return q == null ? List.of() : q.getCallsByChannel(context(), channel);
    }

    /**
     * 指定 Page 的全部记录（按请求归属过滤；非消费式）。
     *
     * <p>用途：popup / 多标签场景下把"另一个页面"的流量排除掉。{@code ownerPageId}
     * 取自 {@link CapturedApiCallView#origin()}，是运行时身份 id，
     * <b>只在本次运行内稳定</b> —— 不要写进用例数据或跨进程传递。
     */
    public List<CapturedApiCallView> getCallsByOwner(String ownerPageId) {
        if (ownerPageId == null) {
            return List.of();
        }
        return getAllApiCalls().stream().filter(v -> v.fromOwner(ownerPageId)).toList();
    }

    // ---- 等待 ----

    /**
     * 先执行页面动作，同时等待本次动作触发的指定 endpoint 的真实 HTTP 响应，返回响应体文本。
     *
     * <p>直接基于 Playwright {@link Page#waitForResponse(java.util.function.Predicate,
     * Page.WaitForResponseOptions, Runnable)} 事件等待：
     * <ul>
     *   <li>动作与等待原子绑定，不存在"动作先跑完、响应已过去"的竞态，也不依赖轮询采集历史；</li>
     *   <li>等待到响应头后调用 {@link Response#finished()} 确保 body 完整，再读取 {@link Response#text()}；</li>
     *   <li>endpoint 匹配口径：完整 URL 相等 / URL 前缀匹配，或 URL 中包含 endpoint 且边界为
     *       {@code / ? #} 或结尾（支持传入 {@code /api/login} 或完整 URL）。</li>
     * </ul>
     *
     * <p>等待超时（Playwright {@link TimeoutError}）、{@link Response#finished()} 返回失败、
     * 无效入参或当前线程无 Page 时返回 null；动作异常与 {@link Response#text()} 读取异常原样向上抛出。
     *
     * @param endpoint  目标接口 URL / URL 前缀 / 路径
     * @param action    触发请求的页面动作
     * @param timeoutMs 等待超时（毫秒，必须大于 0）
     * @return 响应体文本；等待超时 / 响应失败 / 无 Page 等返回 null
     */
    public String waitForApiResponse(String endpoint, Runnable action, long timeoutMs) {
        Response response = awaitResponse(endpoint, action, timeoutMs);
        return response == null ? null : response.text();
    }

    /**
     * 先执行页面动作，等待本次动作触发的指定 endpoint 的真实 HTTP 响应，返回响应快照。
     *
     * <p>与 {@link #waitForApiResponse(String, Runnable, long)} 共用 Playwright
     * {@code Page.waitForResponse} 事件等待；响应完成后直接由 Playwright
     * {@link Response}/{@link Request} 构造 {@link CapturedApiCallView}（{@code stage = BODY_MATERIALIZED}），
     * 不依赖采集历史轮询，也不需要用户操作采集序号或 Predicate。
     *
     * <p>注意：该快照的 {@code channels} 为空、{@code origin} 为 {@link RequestOriginView#UNKNOWN}；
     * 如需路由采集元数据（渠道 / 归属 / 截断标记等），响应后可再查
     * {@link #getLastApiCall(String)} / {@link #getAllApiCalls()}。
     *
     * <p>等待超时、{@link Response#finished()} 返回失败、无 Page、无效入参时返回 null；
     * 动作异常与响应体/元数据读取异常原样向上抛出。
     *
     * @param endpoint  目标接口 URL / URL 前缀 / 路径
     * @param action    触发请求的页面动作
     * @param timeoutMs 等待超时（毫秒，必须大于 0）
     * @return 响应快照；等待超时 / 响应失败 / 无 Page 等返回 null
     */
    public CapturedApiCallView waitForApi(String endpoint, Runnable action, long timeoutMs) {
        long startNanos = FrameworkClock.nanoTime();
        Response response = awaitResponse(endpoint, action, timeoutMs);
        if (response == null) {
            return null;
        }
        long durationMs = TimeUnit.NANOSECONDS.toMillis(FrameworkClock.nanoTime() - startNanos);
        return toView(endpoint, response, durationMs);
    }

    /** 共用事件等待：执行动作并通过 Playwright waitForResponse 等待响应完成；超时/无效/无 Page 返回 null。 */
    private static Response awaitResponse(String endpoint, Runnable action, long timeoutMs) {
        if (endpoint == null || endpoint.isBlank() || action == null || timeoutMs <= 0L) {
            return null;
        }
        Page page = PlaywrightManager.getPage();
        if (page == null) {
            return null;
        }
        AtomicReference<Throwable> actionFailure = new AtomicReference<>();
        try {
            Response response = page.waitForResponse(
                    r -> matchesEndpoint(endpoint, r.url()),
                    new Page.WaitForResponseOptions().setTimeout(timeoutMs),
                    () -> {
                        try {
                            action.run();
                        } catch (RuntimeException | Error failure) {
                            actionFailure.set(failure);
                            throw failure;
                        }
                    });
            if (response == null || response.finished() != null) {
                return null;
            }
            return response;
        } catch (TimeoutError timeout) {
            Throwable failure = actionFailure.get();
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            return null;
        }
    }

    /** 将真实 Playwright 响应转换为只读快照（不依赖 pw-route 采集层）。 */
    private static CapturedApiCallView toView(String endpoint, Response response, long durationMs) {
        Request request = response.request();
        String body = response.text();
        byte[] bodyBytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        Map<String, String> requestHeaders = request == null ? Map.of() : request.allHeaders();
        String method = request == null ? null : request.method();
        return new CapturedApiCallView(
                endpoint,
                method,
                response.url(),
                requestHeaders,
                null,
                response.status(),
                response.headers(),
                body,
                false,
                durationMs,
                false,
                FrameworkClock.currentTimeMillis(),
                Set.of(),
                response.headerValue("content-type"),
                bodyBytes,
                RequestOriginView.UNKNOWN,
                CaptureStage.BODY_MATERIALIZED,
                null);
    }

    /** endpoint 与响应 URL 的匹配：完整相等 / 前缀，或路径段边界匹配（兼容仅传 /api/xxx）。 */
    private static boolean matchesEndpoint(String endpoint, String url) {
        if (endpoint == null || url == null) {
            return false;
        }
        if (url.equals(endpoint) || url.startsWith(endpoint)) {
            return true;
        }
        String needle = endpoint.startsWith("**") ? endpoint.substring(2) : endpoint;
        int idx = url.indexOf(needle);
        if (idx < 0) {
            return false;
        }
        int end = idx + needle.length();
        return end == url.length() || "/?#".indexOf(url.charAt(end)) >= 0;
    }
}