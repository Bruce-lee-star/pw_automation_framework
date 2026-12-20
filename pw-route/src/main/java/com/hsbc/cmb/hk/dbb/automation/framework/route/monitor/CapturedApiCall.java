package com.hsbc.cmb.hk.dbb.automation.framework.route.monitor;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiSecurityDetailsSnapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiServerAddrSnapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiTimingSnapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CaptureStage;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.route.diag.RequestOrigin;
import com.microsoft.playwright.Request;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 一次被采集 API 调用的完整快照（CAPTURE 能力的报告 DTO，不可变）。
 *
 * <p>与 {@link CapturedExchange}（monitor 断言导向）不同，本类是<b>信息导向</b>：
 * 请求侧（方法/URL/头/请求体预览）+ 响应侧（状态码/头/响应体/耗时）+ 元信息（pattern/记录时刻/超时），
 * 供业务层 dump 消费（诊断 / 报告 / 断言辅助）。
 *
 * <p>安全与容量防线：
 * <ul>
 *   <li><b>敏感头脱敏</b>：authorization / cookie / set-cookie / token 等敏感头值一律打码为
 *       {@link SensitiveDataSanitizer#maskToken()}（与全框架统一掩码一致），只保留键名；</li>
 *   <li><b>响应体整存不截断</b>（2026-10-22 用户要求：报告里响应体必须完整可见）；
 *       {@link #responseBodyTruncated()} 恒 false；<b>请求体</b>预览仍按
 *       {@value #REQUEST_BODY_PREVIEW_MAX} 字节裁剪（避免 POST 大表单灌满证据）；</li>
 *   <li><b>防御拷贝</b>：header 快照不可变，杜绝调用方修改内部状态（EI_EXPOSE_REP2）。</li>
 * </ul>
 *
 * <p><b>超大 / base64 响应体的断言指引（P2，2026-10-11）</b>：
 * <ul>
 *   <li><b>整响应即 base64 超长文本</b>（非 JSON）：不要配 {@code expectJsonPath}（必然失败）。
 *       用 status + headers，或 {@code bodyContains}/{@code bodyRegex}（前缀匹配），
 *       或业务层自行解码（{@link #responseBodyBytes()} 取原始字节）。</li>
 *   <li><b>JSON 内嵌 base64 字段</b>：可用 {@code expectJsonPath} 取<b>字段本身</b>（string 值），
 *       断言其<b>长度 / 前缀 / 存在性</b>，不要把超长字段全值当断言目标（物化成本 + 无意义）。</li>
 *   <li><b>断言体上限</b>：monitor 断言受 {@code route.monitor.assert.body.max.bytes}（默认 2 MB）约束，
 *       超限自动降级为仅 status/headers（inconclusive，见 {@code MonitorSink}）——
 *       <b>本 DTO 的采集留存不受影响</b>：原始字节 / 文本仍完整可取。</li>
 *   <li><b>解码缓存</b>：超 1 MB 的响应体 {@code responseBody()} 不缓存解码结果（每次按需解码），
 *       避免超大 String 驻留；需要反复读取时建议业务侧自行持有一次解码结果。</li>
 * </ul>
 *
 * @param pattern                命中的规则 pattern
 * @param method                 请求方法（GET / POST / ...）
 * @param url                    请求完整 URL
 * @param requestHeaders         请求头（敏感值已脱敏，不可变）
 * @param requestBodyPreview     请求体预览（≤2 KiB；null=无请求体）
 * @param responseStatus         实际响应状态码（未等到响应为 null，配合 timedOut）
 * @param responseHeaders        响应头（敏感值已脱敏，不可变）
 * @param responseBody           响应体（captureBody 开启且有响应才非 null；整响应保留不截断）
 * @param responseBodyTruncated  响应体是否被截断（恒 false：当前策略整响应保留）
 * @param durationMs             请求到响应耗时（毫秒；未响应为 -1）
 * @param timedOut               是否在超时窗口内未等到响应
 * @param recordedAtMillis       记录创建时刻（epoch millis）
 * @param body                   响应体<b>载体</b>（{@link CapturedBody}）：非 null 时优先于
 *                               {@code responseBody} / {@code responseBodyBytes}；采集器路径只在载体中
 *                               留一份（不重复占用堆），派发链证据路径无载体（为 null，沿用文本组件）
 * @param captureSeq             采集序号：由 {@link CaptureSink} 分配的<b>严格单调</b>编号，
 *                               标识"第几条采集记录"；非采集路径构造的证据
 *                               （派发链 / monitor 结果渲染）为 {@link #UNSEQUENCED}。
 *                               用途：让等待器只认"动作之后新产生"的记录，避免连续导航下
 *                               上一轮的迟到响应满足新一轮等待（即"过期命中"）。
 * @param origin                 请求归属三元组（所属 Page / Frame / 主文档导航代次），
 *                               由 {@code OriginResolver} 解析；非采集路径为
 *                               {@link RequestOrigin#UNKNOWN}。配合 {@code captureSeq}
 *                               一起表达"谁 / 哪一版导航 / 第几条记录"。
 * @param stage                采集生命周期阶段（见 {@link CaptureStage}）；业务只读查询
 *                               只返回 {@link CaptureStage#BODY_MATERIALIZED}
 * @param bodyUnavailableReason body 为空/未物化的原因（固定英文文案，不含业务数据）；
 *                               null = 无异常
 * @param timing                请求时序快照（框架自有类型；只读 {@code request.timing()} 本地字段）
 * @param securityDetails       TLS 详情快照（框架自有类型；业务线程句柄存活处 fail-open 读取）
 * @param serverAddr            服务端地址快照（框架自有类型；业务线程句柄存活处 fail-open 读取）
 */
public record CapturedApiCall(String pattern, String method, String url,
                              Map<String, String> requestHeaders, String requestBodyPreview,
                              Integer responseStatus, Map<String, String> responseHeaders,
                              String responseBody, boolean responseBodyTruncated,
                              long durationMs, boolean timedOut, long recordedAtMillis,
                              Set<String> channels, String primaryChannel,
                              String contentType, byte[] responseBodyBytes,
                              CapturedBody body, long captureSeq, RequestOrigin origin,
                              CaptureStage stage, String bodyUnavailableReason,
                              ApiTimingSnapshot timing, ApiSecurityDetailsSnapshot securityDetails,
                              ApiServerAddrSnapshot serverAddr) {

    /** 未被采集序号标记（派发链证据等不走 {@code CaptureSink} 的路径）。 */
    public static final long UNSEQUENCED = -1L;

    /**
     * 兼容构造（旧 21 参签名，即新增元数据之前的全参构造）：派发链证据 / monitor 结果渲染 /
     * 测试夹具等既有构造点零改动；三项响应元数据按 null 处理。
     */
    public CapturedApiCall(String pattern, String method, String url,
                           Map<String, String> requestHeaders, String requestBodyPreview,
                           Integer responseStatus, Map<String, String> responseHeaders,
                           String responseBody, boolean responseBodyTruncated,
                           long durationMs, boolean timedOut, long recordedAtMillis,
                           Set<String> channels, String primaryChannel,
                           String contentType, byte[] responseBodyBytes,
                           CapturedBody body, long captureSeq, RequestOrigin origin,
                           CaptureStage stage, String bodyUnavailableReason) {
        this(pattern, method, url, requestHeaders, requestBodyPreview, responseStatus, responseHeaders,
                responseBody, responseBodyTruncated, durationMs, timedOut, recordedAtMillis,
                channels, primaryChannel, contentType, responseBodyBytes,
                body, captureSeq, origin, stage, bodyUnavailableReason, null, null, null);
    }

    /**
     * 兼容构造（旧 19 参签名）：派发链证据 / monitor 结果渲染 / 测试夹具等"已定案快照"路径，
     * 默认视为 {@link CaptureStage#BODY_MATERIALIZED}（无体不可用原因）。
     *
     * <p>保留该签名让既有构造点零改动：采集链路走全参构造显式携带阶段；非采集路径本就代表
     * 一条完整快照，不该被业务只读过滤误伤。
     */
    public CapturedApiCall(String pattern, String method, String url,
                           Map<String, String> requestHeaders, String requestBodyPreview,
                           Integer responseStatus, Map<String, String> responseHeaders,
                           String responseBody, boolean responseBodyTruncated,
                           long durationMs, boolean timedOut, long recordedAtMillis,
                           Set<String> channels, String primaryChannel,
                           String contentType, byte[] responseBodyBytes,
                           CapturedBody body, long captureSeq, RequestOrigin origin) {
        this(pattern, method, url, requestHeaders, requestBodyPreview, responseStatus, responseHeaders,
                responseBody, responseBodyTruncated, durationMs, timedOut, recordedAtMillis,
                channels, primaryChannel, contentType, responseBodyBytes,
                body, captureSeq, origin, CaptureStage.BODY_MATERIALIZED, null);
    }

    /**
     * 兼容构造（旧 12 参签名）：{@code channels} 为空集、{@code primaryChannel} 为 null、
     * {@code captureSeq} 为 {@link #UNSEQUENCED}、{@code origin} 为 {@link RequestOrigin#UNKNOWN}。
     * 阶段沿用 19 参兼容构造的默认（已完成）。
     */
    public CapturedApiCall(String pattern, String method, String url,
                           Map<String, String> requestHeaders, String requestBodyPreview,
                           Integer responseStatus, Map<String, String> responseHeaders,
                           String responseBody, boolean responseBodyTruncated,
                           long durationMs, boolean timedOut, long recordedAtMillis) {
        this(pattern, method, url, requestHeaders, requestBodyPreview, responseStatus, responseHeaders,
                responseBody, responseBodyTruncated, durationMs, timedOut, recordedAtMillis,
                Set.of(), null, null, null, null, UNSEQUENCED, RequestOrigin.UNKNOWN);
    }

    /** 敏感头键（小写比较）：值一律打码。 */
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "api-key", "proxy-authenticate", "www-authenticate");

    /** 头键包含这些片段（小写）也视为敏感（如 x-auth-token）。 */
    private static final String[] SENSITIVE_HEADER_FRAGMENTS = {
            "token", "secret", "password", "credential"
    };

    /** 日志展示用 JSON 缩进器（线程安全，复用同一实例）。 */
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * 防御性拷贝构造：只做"不可变快照"，<b>不做脱敏</b>。
     *
     * <p>口径：<b>数据层保真、渲染层脱敏</b>。业务需要拿到真实响应（例如取整响应、改指定节点后
     * 当 mock 回放），故 header 原值必须保留；脱敏只在 {@link #detail()} 等<b>渲染路径</b>做
     * （见 {@code renderDetail} 里对 {@code sanitize(...)} 的调用），日志/报告因此不会泄露。
     */
    public CapturedApiCall {
        requestHeaders = requestHeaders == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(requestHeaders));
        responseHeaders = responseHeaders == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(responseHeaders));
        // 渠道集合同样做防御性拷贝：静态分析（SpotBugs EI_EXPOSE_REP/REP2）对
        // "持有调用方传入的可变集合"会直接拦构建（pw-core 的 CapturedApiCallView 已踩过两次）。
        channels = channels == null ? Set.of()
                : java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(channels));
        // 数组不是不可变类型：不拷贝会被静态分析判为"存了外部可变对象"（EI_EXPOSE_REP2）并拦下构建。
        responseBodyBytes = responseBodyBytes == null ? null : responseBodyBytes.clone();
        // 兼容构造已显式传"已完成"；全参构造也做 null 兜底，防 NPE 让业务只读过滤失效。
        stage = stage == null ? CaptureStage.BODY_MATERIALIZED : stage;
    }

    /** 只读视图：静态分析要求访问器不得直接返回可变类型字段（与 pw-core 的 CapturedApiCallView 同处理）。 */
    @Override
    public Set<String> channels() {
        return java.util.Collections.unmodifiableSet(channels);
    }

    /**
     * 响应体文本：优先取自载体 {@link #body}（懒解码 + 缓存，避免大 body 一次性物化），
     * 否则回落到 {@code responseBody} 组件（派发链证据只有 preview 文本、没有载体）。
     *
     * <p><b>null 语义</b>：载体与组件同为 null 时返回 {@code null} —— {@code captureBody} 关闭时
     * 必须保持 null（既有消费者依赖此语义），故此处不得触发解码。
     */
    @Override
    public String responseBody() {
        if (body == null) {
            return responseBody;
        }
        // 字符集口径与 CaptureSink.toView 完全一致：MediaType.parse(null) 内部回落 UTF-8，
        // 故此处不再对 null 特判（原先 `contentType == null ? null : ...` 与载体的 UTF-8 回落
        // 形成两份等价实现，是"口径分裂"的温床）。
        return body.text(com.hsbc.cmb.hk.dbb.automation.framework.route.util.MediaType
                .parse(contentType).charset());
    }

    /**
     * 原始响应体字节的<b>副本</b>（数组是不可变类型的例外：不拷贝等于暴露内部表示，静态分析会拦构建）。
     *
     * <p>仅在开启 {@code captureBody} 时有值；文本型与二进制型都会有值，供"精确回放/自行解析"使用。
     */
    @Override
    public byte[] responseBodyBytes() {
        if (body != null) {
            return body.readAll();      // readAll() 本身返回副本
        }
        return responseBodyBytes == null ? null : responseBodyBytes.clone();
    }

    /** 请求体预览上限（与 {@code CapturedExchange} 对齐）。 */
    private static final int REQUEST_BODY_PREVIEW_MAX = 2048;

    /**
     * 字段式构造入口（响应侧可为空）——供 route 派发链与 monitor 结果证据共用一套渲染。
     */
    public static CapturedApiCall of(String pattern, String method, String url,
                                     Map<String, String> requestHeaders, String requestBodyPreview,
                                     Integer responseStatus, Map<String, String> responseHeaders,
                                     String responseBody, boolean responseBodyTruncated,
                                     long durationMs, boolean timedOut) {
        return new CapturedApiCall(pattern, method, url, requestHeaders, requestBodyPreview,
                responseStatus, responseHeaders, responseBody, responseBodyTruncated,
                durationMs, timedOut, FrameworkClock.currentTimeMillis());
    }

    /**
     * 从 Playwright 请求对象构造快照 —— 供<b>派发链</b>上报"命中/动作"证据（MOCK / MODIFY / DELAY
     * 没有响应侧观测队列，其请求侧信息只能这样取；请求体按 {@value #REQUEST_BODY_PREVIEW_MAX} 字节截断）。
     */
    public static CapturedApiCall ofRequest(String pattern, Request request, Integer responseStatus,
                                            Map<String, String> responseHeaders, String responseBody,
                                            boolean responseBodyTruncated, long durationMs, boolean timedOut) {
        String postData = request == null ? null : request.postData();
        String preview = postData == null ? null
                : (postData.length() > REQUEST_BODY_PREVIEW_MAX
                        ? postData.substring(0, REQUEST_BODY_PREVIEW_MAX) + CaptureLimits.PREVIEW_MASK : postData);
        return new CapturedApiCall(pattern,
                request == null ? null : request.method(),
                request == null ? null : request.url(),
                request == null ? Map.of() : request.headers(),
                preview, responseStatus, responseHeaders, responseBody, responseBodyTruncated,
                durationMs, timedOut, FrameworkClock.currentTimeMillis());
    }

    /** 在 {@link #detail()} 尾部追加自定义行（如 rule / applied / result），供路由证据使用。 */
    public String detailWith(String... extraLines) {
        StringBuilder d = new StringBuilder(detail());
        if (extraLines != null) {
            for (String line : extraLines) {
                if (line != null && !line.isEmpty()) {
                    for (String part : line.split("\n", -1)) {
                        d.append('\n').append("  ").append(part);
                    }
                }
            }
        }
        return d.toString();
    }

    /** 覆盖 record accessor：返回不可变拷贝（防调用方修改内部快照）。 */
    @Override
    public Map<String, String> requestHeaders() {
        return Map.copyOf(requestHeaders);
    }

    /** 覆盖 record accessor：返回不可变拷贝（防调用方修改内部快照）。 */
    @Override
    public Map<String, String> responseHeaders() {
        return Map.copyOf(responseHeaders);
    }

    /** 脱敏 + 不可变拷贝；null 视为空 Map。掩码取全框架统一值（{@link SensitiveDataSanitizer#maskToken()}）。 */
    private static Map<String, String> sanitize(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        String mask = SensitiveDataSanitizer.maskToken();
        Map<String, String> copy = new LinkedHashMap<>(headers.size());
        for (Map.Entry<String, String> e : headers.entrySet()) {
            copy.put(e.getKey(), isSensitive(e.getKey()) ? mask : e.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    /** 键名（小写）命中敏感集或含敏感片段 → 打码。 */
    private static boolean isSensitive(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (SENSITIVE_HEADERS.contains(lower)) {
            return true;
        }
        for (String fragment : SENSITIVE_HEADER_FRAGMENTS) {
            if (lower.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    /** 单行摘要（供日志 / 报告首行展示）。URL 已脱敏；null 值不出现（不打印 null 占位）。 */
    public String summary() {
        StringBuilder s = new StringBuilder(96);
        if (timedOut) {
            s.append("[timeout] ");
        } else if (responseStatus != null) {
            s.append("[status=").append(responseStatus).append("] ");
        }
        if (method != null) {
            s.append(method).append(' ');
        }
        s.append(SensitiveDataSanitizer.sanitizeUrl(url));
        if (pattern != null && !pattern.isEmpty()) {
            s.append(" (pattern=").append(pattern).append(')');
        }
        return s.toString().trim();
    }

    /**
     * 多行 pretty 明细（供日志展示）：规则 / 请求 / 响应三段式，头逐行、体自动 JSON 缩进。
     *
     * <p><b>绝不抛异常、绝不影响主流程</b>：体是否为 JSON 均可——JSON 体自动缩进，非 JSON 体原样
     * （仅脱敏），解析失败一律回退；任何展示期异常都退化为 {@link #summary()}。</p>
     *
     * <p>头值构造期已脱敏；体先经 {@link SensitiveDataSanitizer#sanitizeBody(String)} 打码，
     * <b>响应体整体渲染不截断</b>（2026-10-22 用户要求：报告里响应体必须完整可见）。示例：
     * <pre>{@code
     * [Route] captured api {
     *   pattern   : profile/list
     *   request   : POST https://host/.../profile/list
     *   duration  : 417ms
     *   reqHeaders:
     *     accept: application/json
     *     cookie: ***
     *   reqBody:
     *     {
     *       "user": "u"
     *     }
     *   response  : 200
     *   respHeaders:
     *     content-type: application/json
     *   respBody:
     *     {
     *       "updateContctOverlayFlag": "Y"
     *     }
     * }
     * }</pre>
     */
    public String detail() {
        try {
            return renderDetail();
        } catch (RuntimeException e) {
            // 展示失败绝不上抛：退化为摘要，采集/断言等主流程不受影响
            return summary();
        }
    }

    /**
     * pretty 明细渲染（受 {@link #detail()} 的 catch 保护）。
     *
     * <p><b>null / 空的字段整行不显示</b>（不打印 {@code null}、也不打印 {@code (none)} 占位）——
     * 报告里每一行都是"确实有值"的信息；块内文案一律英文（报告可被跨团队直接阅读）。</p>
     */
    private String renderDetail() {
        StringBuilder d = new StringBuilder("{\n");
        appendField(d, "pattern", pattern);
        if (method != null || url != null) {
            appendField(d, "request", (method == null ? "" : method + " ")
                    + SensitiveDataSanitizer.sanitizeUrl(url));
        }
        if (durationMs >= 0) {
            appendField(d, "duration", durationMs + "ms");
        }
        // 渲染期脱敏：记录里是原始值，日志/报告必须打码（sanitize 只在此处使用）
        appendHeaders(d, "reqHeaders", sanitize(requestHeaders));
        appendBody(d, "reqBody", requestBodyPreview);
        if (timedOut) {
            appendField(d, "response", "[timeout]");
        } else {
            appendField(d, "response", responseStatus);
        }
        appendHeaders(d, "respHeaders", sanitize(responseHeaders));
        appendBody(d, "respBody", responseBody());
        d.append('}');
        return d.toString();
    }

    /** 单字段行（{@code label} 补齐到 10 字符后接 {@code ": "}）；null / 空值整行不输出。 */
    static void appendField(StringBuilder d, String label, Object value) {
        if (label == null || value == null) {
            return;
        }
        String text = String.valueOf(value);
        if (text.isEmpty()) {
            return;
        }
        d.append("  ").append(label);
        for (int i = label.length(); i < FIELD_LABEL_WIDTH; i++) {
            d.append(' ');
        }
        d.append(": ").append(text).append('\n');
    }

    /** 字段名对齐宽度（{@code "  " + label 补齐至该宽度 + ": "}）。 */
    private static final int FIELD_LABEL_WIDTH = 10;

    /** 头段落：逐行 {@code key: value}；整段为空（或值全为 null）时整段不输出。 */
    private static void appendHeaders(StringBuilder d, String label, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        d.append("  ").append(label);
        for (int i = label.length(); i < FIELD_LABEL_WIDTH; i++) {
            d.append(' ');
        }
        d.append(":\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getValue() != null) {
                d.append("    ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
        }
    }

    /**
     * 体段落：整体缩进 4 空格（JSON 自动 pretty；空体整段省略）。
     *
     * <p><b>整响应保留、不截断</b>（2026-10-22 用户要求：报告里响应体必须完整可见）。
     * 原实现按 {@code 4096} 上限截断并附 {@code [evidence limited ...]} 标记，
     * 导致报告里的响应/请求体永远看不到全貌；现已整体渲染，只对 {@code responseBody()} /
     * {@code responseBodyBytes()} 作脱敏与 JSON 美化，不做任何裁剪。
     */
    private static void appendBody(StringBuilder d, String label, String body) {
        if (body == null || body.isEmpty()) {
            return;
        }
        d.append("  ").append(label).append(':').append('\n');
        for (String line : prettyBody(body).split("\n", -1)) {
            d.append("    ").append(line).append('\n');
        }
    }

    /**
     * 体脱敏 + JSON 缩进。非 JSON 体（HTML / 文本 / 二进制文本等）<b>原样返回</b>（已脱敏），
     * 绝不因"不是 JSON"而报错；脱敏失败时宁可不出内容也不泄露。
     */
    private static String prettyBody(String body) {
        String safe;
        try {
            safe = SensitiveDataSanitizer.sanitizeBody(body);
        } catch (RuntimeException e) {
            return "[body unavailable]";
        }
        String trimmed = safe == null ? "" : safe.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return PRETTY_GSON.toJson(JsonParser.parseString(trimmed));
            } catch (RuntimeException notJson) {
                // 看起来像 JSON 但解析失败 → 回退脱敏原文
                return safe;
            }
        }
        return safe;
    }
}
