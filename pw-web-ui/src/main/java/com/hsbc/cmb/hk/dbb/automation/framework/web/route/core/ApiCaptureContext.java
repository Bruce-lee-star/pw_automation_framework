package com.hsbc.cmb.hk.dbb.automation.framework.web.route.core;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQuery;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQueryRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView;

import java.util.List;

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
 * <p>本类只依赖 pw-core 的 SPI、同模块的 {@code PlaywrightManager} 与框架自有只读视图，
 * <b>不依赖 pw-route</b>（pw-web-ui 的模块边界）；pw-route 不在 classpath 时各查询方法安全返回空结果。
 *
 * <p>公开 API 保持面向业务的简单形态：
 * <ul>
 *   <li>查询：{@link #getAllApiCalls()} / {@link #getLastApiCall(String)} /
 *       {@link #getStoredResponse(String)} 等快照方法（非消费式）；</li>
 *   <li>等待：{@link #waitForApiResponse(String, Runnable, long)} 复用 route 采集序号与
 *       {@link ApiCaptureQuery#waitForApi(Object, java.util.function.Predicate, long, long)} 历史通道，
 *       不再注册 Playwright response 事件，也不对共享 Connection 做协议调用。</li>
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
        return com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager.getContext();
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
     *   <li>该 endpoint 没有<b>被采集且已定案</b>的记录：默认只采集 MONITOR 主渠道规则，
     *       其余渠道需显式 {@code .capture()} 或 {@code route.capture.all.type=true}；</li>
     *   <li>请求仍在等待响应或响应体仍在等待物化 —— 业务只读查询<b>不返回未定案记录</b>，
     *       本方法为即时查询、不等待；需要等待请用
     *       {@link #waitForApiResponse(String, Runnable, long)}；</li>
     *   <li>规则显式 {@code .captureBody(false)}：记录已物化、对业务可见，但按配置不读体，
     *       故 {@code responseBody()} 为 null；</li>
     *   <li>3xx 重定向 / SSE 流式 / 句柄回收 / 读取失败 / 超时：记录已定案、对业务可见，
     *       status/headers/timing 与请求快照保留，但响应体为 null；
     *       可经 {@link CapturedApiCallView#bodyUnavailableReason()} 判断原因；</li>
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
     * 先执行页面动作，同时等待本次动作触发的指定 endpoint 的采集快照，返回响应体文本。
     *
     * <p>等待通道复用 route 已有的采集序号 + 非消费式历史：动作前取
     * {@link ApiCaptureQuery#capturedApiSequence(Object)} 作为门槛，动作后只接受门槛之后的新记录，
     * 避免上一轮迟到响应被误命中。不再使用 {@code Page.waitForResponse}，也就不存在额外的
     * response 事件订阅与共享 Connection 上的 {@code Response.finished()/text()} 协议调用。
     *
     * <p>endpoint 匹配口径：完整 URL 相等 / URL 前缀匹配，或 URL 中包含 endpoint 且边界为
     * {@code / ? #} 或结尾（支持传入 {@code /api/login} 或完整 URL）。
     *
     * <p>等待超时、无 SPI、无效入参返回 null；动作异常原样向上抛出。响应体不可读的终态
     * 也返回 null，可改用 {@link #waitForApi(String, Runnable, long)} 查看完整快照与原因。
     *
     * @param endpoint  目标接口 URL / URL 前缀 / 路径
     * @param action    触发请求的页面动作
     * @param timeoutMs 等待超时（毫秒，必须大于 0）
     * @return 响应体文本；等待超时 / 响应失败 / 无 SPI 等返回 null
     */
    public String waitForApiResponse(String endpoint, Runnable action, long timeoutMs) {
        CapturedApiCallView view = awaitCaptured(endpoint, action, timeoutMs);
        return view == null ? null : view.responseBody();
    }

    /**
     * 先执行页面动作，等待本次动作触发的指定 endpoint 的采集快照，并返回完整只读快照。
     *
     * <p>与 {@link #waitForApiResponse(String, Runnable, long)} 共用采集序号等待通道；
     * 返回的是 route 侧已由真实引擎复核的唯一快照（渠道 / 归属 / 阶段 / bodyUnavailableReason
     * 均来自采集层），不再由本门面直接构造 Playwright Response 视图。
     *
     * <p>等待超时、无 SPI、无效入参返回 null；动作异常原样向上抛出。
     *
     * @param endpoint  目标接口 URL / URL 前缀 / 路径
     * @param action    触发请求的页面动作
     * @param timeoutMs 等待超时（毫秒，必须大于 0）
     * @return 采集快照；等待超时 / 无 SPI / 无效入参返回 null
     */
    public CapturedApiCallView waitForApi(String endpoint, Runnable action, long timeoutMs) {
        return awaitCaptured(endpoint, action, timeoutMs);
    }

    /** 动作前取采集门槛 → 执行动作 → 在历史通道上等待门槛之后的新记录。 */
    private static CapturedApiCallView awaitCaptured(String endpoint, Runnable action, long timeoutMs) {
        if (endpoint == null || endpoint.isBlank() || action == null || timeoutMs <= 0L) {
            return null;
        }
        ApiCaptureQuery q = query();
        if (q == null) {
            return null;
        }
        long sequence = q.capturedApiSequence(context());
        long minCaptureSeq = sequence < 0L ? 0L : sequence + 1L;
        action.run();
        return q.waitForApi(context(), view -> matchesEndpoint(endpoint, view.url()), timeoutMs, minCaptureSeq);
    }

    /** endpoint 与快照 URL 的匹配：完整相等 / 前缀，或路径段边界匹配（兼容仅传 /api/xxx）。 */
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
