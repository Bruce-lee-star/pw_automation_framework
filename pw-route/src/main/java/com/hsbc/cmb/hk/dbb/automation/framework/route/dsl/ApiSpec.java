package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 路由规则（不可变快照）。
 *
 * <p>并发安全设计：所有字段 {@code final}，集合一律不可变拷贝，发布后任何线程读取
 * 都不需要锁。规则一经构建不可修改——「修改规则」的唯一途径是构建新规则并发布到
 * {@code GenerationRegistry}（代际切换），读侧无锁。
 *
 * <p>匹配条件（match* / only* / allowAll*）语义对齐现有 {@code RouteDsl}：
 * <ul>
 *   <li>{@code matchMethod} 精确匹配（忽略大小写）；</li>
 *   <li>{@code matchHeader} / {@code matchQuery} 精确匹配，全部条件须同时满足；</li>
 *   <li>{@code matchContentType} / {@code matchReferrer} / {@code matchOrigin} /
 *       {@code matchFrameUrl} 为包含匹配；</li>
 *   <li>{@code matchBodyRegex} 为 Java 正则，仅对 POST/PUT 请求体生效（无 body 则不匹配）；</li>
 *   <li>{@code onlyMainFrame} 默认 {@code true}（跳过 iframe/worker 请求）；</li>
 *   <li>{@code onlyApiCall(true)}：跳过导航请求；未显式设置 resourceType 时仅匹配 xhr/fetch。</li>
 * </ul>
 *
 * <p><b>两个 Mock 响应体通道（互斥）</b>：{@code mockBody(String)} 是文本通道（字符集由
 * {@code mockContentType} 决定）；{@code mockBodyBytes(byte[])} 是<b>字节保真</b>通道，交付给
 * Playwright 的 {@code FulfillOptions.setBodyBytes}，供图片 / protobuf / gzip 等<b>非文本</b>体使用。
 * 两者同时设置会在 {@code build()} 期 fail-fast（避免"到底回放哪个体"的歧义）；字节通道在<b>入参与
 * 读取两端</b>都做防御性拷贝，故外部数组的后续改动不会影响已发布的不可变规则。
 */
public final class ApiSpec {

    /** URL pattern（Playwright glob，如 /api/users/**）。 */
    private final String pattern;

    /** 能力。 */
    private final RouteCapability capability;

    /** 被显式停止（stop* 系列）的能力位掩码——规则仍注册，dispatch 时跳过。 */
    private final Set<RouteCapability> disabled;

    // ── MOCK 参数 ──
    private final Integer mockStatus;
    private final String mockBody;
    /**
     * 二进制 Mock 响应体（字节<b>保真</b>通道）：与 {@link #mockBody} <b>互斥</b>（同时设置会在
     * {@code build()} 时报错，避免"到底回放哪个体"的歧义）。
     *
     * <p>供图片 / protobuf / gzip 等<b>非文本</b>体使用 —— 走 {@code mockBody(String)} 通道会因
     * UTF-8 往返而损坏。不可变：构造期做防御性拷贝（数组非不可变类型）。
     */
    private final byte[] mockBodyBytes;
    private final String mockContentType;
    private final Map<String, String> mockHeaders;
    /** 显式 intercept 语义：拦截真实响应（与静态 mockBody 互斥）。 */
    private final boolean mockIntercept;
    /** intercept / 静态 mock 后的响应体操作（SET / ADD / REMOVE，内容类型感知，见 FieldReplacer）。 */
    private final List<BodyOp> mockBodyOps;
    /** 条件响应体操作（when 条件满足才执行 thenSet/thenAdd/thenRemove；仅 JSON 响应生效）。 */
    private final List<ConditionalField> conditionalReplacements;

    // ── MODIFY_REQUEST 参数（resume overrides）──
    private final Map<String, String> requestHeadersToSet;
    private final Set<String> requestHeadersToRemove;
    /** body 级修改操作（内容类型感知路由，见 RequestBodyModifier）。 */
    private final List<BodyOp> bodyOps;
    /** 修改请求 HTTP 方法（对齐现有 RouteDsl.modifyMethod；resume(options.setMethod) 单请求实现）。 */
    private final String modifyMethod;

    // ── DELAY 参数 ──
    private final long delayMs;
    /** 随机延迟区间（毫秒）；0=未启用随机（使用固定 delayMs）。 */
    private final long delayMinMs;
    private final long delayMaxMs;

    // ── MONITOR 参数 ──
    private final Integer expectStatus;
    private final Map<String, Object> jsonPathAssertions;
    private final String expectBodyContains;
    private final String expectBodyRegex;
    private final Map<String, String> formFieldAssertions;
    private final long monitorTimeoutMs;
    /** 是否记录请求/响应信息（对齐现有 RouteDsl.record，默认 true）。 */
    private final boolean record;
    /** 目标匹配后是否自动停止监控（对齐现有 RouteDsl.autoStopOnMatch，默认 false=持续）。 */
    private final boolean autoStopOnMatch;
    /** 最小匹配次数（与 autoStopOnMatch 配合，默认 1）。 */
    private final int minMatches;

    // ── CAPTURE 参数（横切采集：与能力正交，对 mock/modify/delay/monitor 统一生效）──
    /** 采集决策状态（单值替代 capture/captureImplicit/captureExplicitlyOff 三个布尔）。 */
    private final CaptureState captureState;
    /** 响应体采集决策状态（替代 captureBody/captureBodyExplicitlyOff 两个布尔）。 */
    private final BodyCaptureState captureBodyState;
    /** 响应体采集上限配置位（字节，默认 {@value CaptureLimits#DEFAULT_BODY_LIMIT_BYTES}）；当前不参与截断，运行时整份保留响应体。 */
    private final int captureBodyLimitBytes;

    /**
     * 采集决策四态：未设置 / MONITOR 默认开启 / 显式开启 / 显式关闭。
     * 显式关闭优先于一切（压过 MONITOR 默认与全局 {@code route.capture.all.type}）；
     * 显式开启不随 MONITOR 停止失效；MONITOR 默认随能力停止失效。
     */
    private enum CaptureState {
        DEFAULT(false, false, false),
        MONITOR_DEFAULT(true, true, false),
        EXPLICIT_ON(true, false, false),
        EXPLICIT_OFF(false, false, true);

        final boolean enabled;
        final boolean implicit;
        final boolean explicitlyOff;

        CaptureState(boolean enabled, boolean implicit, boolean explicitlyOff) {
            this.enabled = enabled;
            this.implicit = implicit;
            this.explicitlyOff = explicitlyOff;
        }
    }

    /** 响应体采集三态：未设置 / 开启 / 显式关闭（显式关闭优先于全局默认）。 */
    private enum BodyCaptureState {
        DEFAULT(false, false),
        ON(true, false),
        OFF(false, true);

        final boolean enabled;
        final boolean explicitlyOff;

        BodyCaptureState(boolean enabled, boolean explicitlyOff) {
            this.enabled = enabled;
            this.explicitlyOff = explicitlyOff;
        }
    }

    /** 合并采集状态：显式关闭保守传染，其次显式开启，再其次 MONITOR 默认。 */
    private static CaptureState mergeCapture(CaptureState a, CaptureState b) {
        if (a == CaptureState.EXPLICIT_OFF || b == CaptureState.EXPLICIT_OFF) {
            return CaptureState.EXPLICIT_OFF;
        }
        if (a == CaptureState.EXPLICIT_ON || b == CaptureState.EXPLICIT_ON) {
            return CaptureState.EXPLICIT_ON;
        }
        if (a == CaptureState.MONITOR_DEFAULT || b == CaptureState.MONITOR_DEFAULT) {
            return CaptureState.MONITOR_DEFAULT;
        }
        return CaptureState.DEFAULT;
    }

    /** 合并响应体采集状态：显式关闭优先，其次开启。 */
    private static BodyCaptureState mergeBodyCapture(BodyCaptureState a, BodyCaptureState b) {
        if (a == BodyCaptureState.OFF || b == BodyCaptureState.OFF) {
            return BodyCaptureState.OFF;
        }
        if (a == BodyCaptureState.ON || b == BodyCaptureState.ON) {
            return BodyCaptureState.ON;
        }
        return BodyCaptureState.DEFAULT;
    }

    // ── 匹配条件 ──
    private final String matchMethod;
    private final Set<String> resourceTypes;
    private final Map<String, String> matchHeaders;
    private final Map<String, String> matchQueryParams;
    private final String matchBodyRegex;
    private final String matchContentType;
    private final String matchReferrer;
    private final String matchOrigin;
    private final String matchFrameUrl;
    private final boolean onlyMainFrame;
    private final boolean onlyApiCall;

    // ── 公共参数 ──
    /**
     * 最多处理次数（委托 Playwright 原生 RouteOptions.times，用尽自动注销）。
     * <p>三态：<ul>
     *   <li>{@code null} = 未设置（UNSET）——合并时不覆盖旧值；</li>
     *   <li>{@code 0} = 显式不限次数（UNLIMITED）——合并时覆盖旧值；</li>
     *   <li>{@code >0} = 有限次数（LIMITED）。</li>
     * </ul>
     * 仅 {@code LIMITED} 向驱动传 {@code RouteOptions.times}；其余两态均不传（Playwright 默认不限）。
     */
    private final Integer times;

    /** {@code times} 的三种显式状态（区分"未设置"与"显式不限次数"）。 */
    public enum TimesMode { UNSET, UNLIMITED, LIMITED }

    private ApiSpec(Builder b) {
        this.pattern = b.pattern;
        this.capability = b.capability;
        this.disabled = Collections.unmodifiableSet(new LinkedHashSet<>(b.disabled));
        this.mockStatus = b.mockStatus;
        this.mockBody = b.mockBody;
        // 数组非不可变类型：构造期防御性拷贝，避免外部后续改动影响"不可变规则"
        this.mockBodyBytes = b.mockBodyBytes == null ? null : b.mockBodyBytes.clone();
        this.mockContentType = b.mockContentType;
        this.mockHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(b.mockHeaders));
        this.mockIntercept = b.mockIntercept;
        this.mockBodyOps = Collections.unmodifiableList(new ArrayList<>(b.mockBodyOps));
        this.conditionalReplacements = Collections.unmodifiableList(new ArrayList<>(b.conditionalReplacements));
        this.requestHeadersToSet = Collections.unmodifiableMap(new LinkedHashMap<>(b.requestHeadersToSet));
        this.requestHeadersToRemove = Collections.unmodifiableSet(new LinkedHashSet<>(b.requestHeadersToRemove));
        this.bodyOps = Collections.unmodifiableList(new ArrayList<>(b.bodyOps));
        this.modifyMethod = b.modifyMethod;
        this.delayMs = b.delayMs;
        this.delayMinMs = b.delayMinMs;
        this.delayMaxMs = b.delayMaxMs;
        this.expectStatus = b.expectStatus;
        this.jsonPathAssertions = Collections.unmodifiableMap(new LinkedHashMap<>(b.jsonPathAssertions));
        this.expectBodyContains = b.expectBodyContains;
        this.expectBodyRegex = b.expectBodyRegex;
        this.formFieldAssertions = Collections.unmodifiableMap(new LinkedHashMap<>(b.formFieldAssertions));
        this.monitorTimeoutMs = b.monitorTimeoutMs;
        this.record = b.record;
        this.autoStopOnMatch = b.autoStopOnMatch;
        this.minMatches = b.minMatches;
        this.captureState = b.captureState;
        this.captureBodyState = b.captureBodyState;
        this.captureBodyLimitBytes = b.captureBodyLimitBytes;
        this.times = b.times;
        this.matchMethod = b.matchMethod;
        if (b.resourceTypes == null) {
            this.resourceTypes = null;
        } else {
            this.resourceTypes = Collections.unmodifiableSet(new LinkedHashSet<>(b.resourceTypes));
        }
        this.matchHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(b.matchHeaders));
        this.matchQueryParams = Collections.unmodifiableMap(new LinkedHashMap<>(b.matchQueryParams));
        this.matchBodyRegex = b.matchBodyRegex;
        this.matchContentType = b.matchContentType;
        this.matchReferrer = b.matchReferrer;
        this.matchOrigin = b.matchOrigin;
        this.matchFrameUrl = b.matchFrameUrl;
        this.onlyMainFrame = b.onlyMainFrame;
        this.onlyApiCall = b.onlyApiCall;
    }

    /**
     * 全字段复制构造（stop 系列专用）：保留原规则全部行为参数，仅替换能力位掩码。
     * 规则不可变——「修改」的唯一途径是产出新实例并发布到代际注册表。
     */
    private ApiSpec(ApiSpec from, Set<RouteCapability> disabled) {
        this.pattern = from.pattern;
        this.capability = from.capability;
        this.disabled = Collections.unmodifiableSet(new LinkedHashSet<>(disabled));
        this.mockStatus = from.mockStatus;
        this.mockBody = from.mockBody;
        this.mockBodyBytes = from.mockBodyBytes;   // 已由构造期拷贝持有，内部不可变实例间共享只读数组
        this.mockContentType = from.mockContentType;
        this.mockHeaders = from.mockHeaders;
        this.mockIntercept = from.mockIntercept;
        this.mockBodyOps = from.mockBodyOps;
        this.conditionalReplacements = from.conditionalReplacements;
        this.requestHeadersToSet = from.requestHeadersToSet;
        this.requestHeadersToRemove = from.requestHeadersToRemove;
        this.bodyOps = from.bodyOps;
        this.modifyMethod = from.modifyMethod;
        this.delayMs = from.delayMs;
        this.delayMinMs = from.delayMinMs;
        this.delayMaxMs = from.delayMaxMs;
        this.expectStatus = from.expectStatus;
        this.jsonPathAssertions = from.jsonPathAssertions;
        this.expectBodyContains = from.expectBodyContains;
        this.expectBodyRegex = from.expectBodyRegex;
        this.formFieldAssertions = from.formFieldAssertions;
        this.monitorTimeoutMs = from.monitorTimeoutMs;
        this.record = from.record;
        this.autoStopOnMatch = from.autoStopOnMatch;
        this.minMatches = from.minMatches;
        this.captureState = from.captureState;
        this.captureBodyState = from.captureBodyState;
        this.captureBodyLimitBytes = from.captureBodyLimitBytes;
        this.times = from.times;
        this.matchMethod = from.matchMethod;
        if (from.resourceTypes == null) {
            this.resourceTypes = null;
        } else {
            this.resourceTypes = Collections.unmodifiableSet(new LinkedHashSet<>(from.resourceTypes));
        }
        this.matchHeaders = from.matchHeaders;
        this.matchQueryParams = from.matchQueryParams;
        this.matchBodyRegex = from.matchBodyRegex;
        this.matchContentType = from.matchContentType;
        this.matchReferrer = from.matchReferrer;
        this.matchOrigin = from.matchOrigin;
        this.matchFrameUrl = from.matchFrameUrl;
        this.onlyMainFrame = from.onlyMainFrame;
        this.onlyApiCall = from.onlyApiCall;
    }

    /**
     * 标记某能力为已停止（返回新实例；原实例不受影响）。
     * 已停止时返回 this（幂等）。
     */
    public ApiSpec withStopped(RouteCapability capability) {
        if (disabled.contains(capability)) {
            return this;
        }
        Set<RouteCapability> next = new LinkedHashSet<>(disabled);
        next.add(capability);
        return new ApiSpec(this, next);
    }

    /** 该能力是否已被显式停止（stop* 系列）。 */
    public boolean isStopped(RouteCapability capability) {
        return disabled.contains(capability);
    }

    /**
     * 能力位"字段就绪"判定（同 V1 {@code PriorityPolicy.hasModifyCapability}）：
     * 该能力是否在当前合并规则中实际携带参数。dispatcher 据此在单 handler 内决定时序编排步骤，
     * 而非依赖 {@link #capability()} 单标签（合并规则下 capability 仅为日志主标签）。
     */
    public boolean hasModifyFields() {
        return !requestHeadersToSet.isEmpty() || !requestHeadersToRemove.isEmpty()
                || !bodyOps.isEmpty() || modifyMethod != null;
    }

    /** 同 {@link #hasModifyFields()}：MOCK 能力是否携带伪造/拦截参数。 */
    public boolean hasMockFields() {
        // mockBodyBytes 必须计入：否则"只设字节体"的规则会被判为"无活跃能力位"，
        // RouteDispatcher 直接 fallback ⇒ 规则静默失效（字节通道引入时的真实缺陷）。
        return mockStatus != null || mockBody != null || mockBodyBytes != null || mockContentType != null
                || !mockHeaders.isEmpty() || mockIntercept
                || !mockBodyOps.isEmpty() || !conditionalReplacements.isEmpty();
    }

    /** MONITOR 能力是否携带观测参数（响应侧断言 / 自动停止 / 采集），供诊断与退役令牌判定。 */
    public boolean hasMonitorFields() {
        return expectStatus != null || hasBodyAssertions() || autoStopOnMatch;
    }

    /**
     * 按能力位分发的能力字段就绪判定（供 GenerationRegistry 的令牌校验、退役判定复用）。
     */
    public boolean hasCapabilityFields(RouteCapability cap) {
        switch (cap) {
            case MOCK:
                return hasMockFields();
            case MODIFY_REQUEST:
                return hasModifyFields();
            case DELAY:
                return delayMs > 0 || delayMinMs > 0 || delayMaxMs > 0;
            case MONITOR:
                return hasMonitorFields();
            default:
                return false;
        }
    }

    // ==================== 采集渠道（API 信息采集的分渠道标注与采集判定） ====================

    /** 采集渠道名：MONITOR（默认采集类型）。 */
    public static final String CHANNEL_MONITOR = "MONITOR";
    /** 采集渠道名：DELAY。 */
    public static final String CHANNEL_DELAY = "DELAY";
    /** 采集渠道名：MODIFY（对应 {@link RouteCapability#MODIFY_REQUEST}，对外统一叫 MODIFY）。 */
    public static final String CHANNEL_MODIFY = "MODIFY";
    /** 采集渠道名：MOCK。 */
    public static final String CHANNEL_MOCK = "MOCK";

    /**
     * 本规则命中的<b>全部</b>能力渠道——用于采集记录的"分渠道"标注。
     *
     * <p>判定口径与 {@code RouteDispatcher} 的 hasDelay/hasModify/hasMock/hasMonitor
     * <b>完全一致</b>（该处改为直接复用本方法，避免两份判定漂移）：DELAY = 未停止且携带 delay 参数；
     * MODIFY / MOCK / MONITOR 同理要求"未停止 + 字段就绪"。
     *
     * @return 不可变集合（可能为空集：无任何活跃渠道的规则不会被采集）
     */
    public java.util.Set<String> activeChannels() {
        java.util.Set<String> channels = new java.util.LinkedHashSet<>(4);
        if (!isStopped(RouteCapability.MONITOR) && hasMonitorFields()) {
            channels.add(CHANNEL_MONITOR);
        }
        if (!isStopped(RouteCapability.DELAY) && (delayMs > 0 || delayMinMs > 0 || delayMaxMs > 0)) {
            channels.add(CHANNEL_DELAY);
        }
        if (!isStopped(RouteCapability.MODIFY_REQUEST) && hasModifyFields()) {
            channels.add(CHANNEL_MODIFY);
        }
        if (!isStopped(RouteCapability.MOCK) && hasMockFields()) {
            channels.add(CHANNEL_MOCK);
        }
        return java.util.Collections.unmodifiableSet(channels);
    }

    /**
     * 本规则的<b>主渠道</b>——采集"是否入库"的判定依据（配合 {@code route.capture.all.type}）。
     *
     * <p>优先级：{@code MONITOR > DELAY > MODIFY > MOCK}。MONITOR 高于 DELAY 的原因：
     * {@code .monitor().delay()} 本质是"被延迟的观测规则"，按默认口径（只采 MONITOR）就应被采到；
     * 同时记录里仍保留完整 {@code channels}（含 DELAY），故"延迟的 api 信息"照样能查到。
     *
     * @return 渠道名（见 {@code CHANNEL_*}）；无任何活跃渠道时返回 {@code null}
     */
    public String primaryChannel() {
        java.util.Set<String> channels = activeChannels();
        if (channels.contains(CHANNEL_MONITOR)) {
            return CHANNEL_MONITOR;
        }
        if (channels.contains(CHANNEL_DELAY)) {
            return CHANNEL_DELAY;
        }
        if (channels.contains(CHANNEL_MODIFY)) {
            return CHANNEL_MODIFY;
        }
        if (channels.contains(CHANNEL_MOCK)) {
            return CHANNEL_MOCK;
        }
        // 【宽松回退：口径二】没有任何"字段就绪"渠道时，按规则【声明的主能力】判定 ——
        // 即"声明了 .monitor() 就算 MONITOR 类型"（反之裸 .mock()/.modifyRequest()/.delay() 归各自渠道，
        // 仍受 route.capture.all.type 控制，不会因此被默认采集）。
        RouteCapability declared = capability();
        if (declared == null) {
            return null;
        }
        switch (declared) {
            case MONITOR:
                return CHANNEL_MONITOR;
            case DELAY:
                return CHANNEL_DELAY;
            case MODIFY_REQUEST:
                return CHANNEL_MODIFY;
            case MOCK:
                return CHANNEL_MOCK;
            default:
                return null;
        }
    }

    /**
     * 合并另一条同 pattern 规则（V1 单规则多能力位模型：后注册覆盖先注册、匹配条件后者优先、
     * 集合类字段 union、disabled 集合 union）。返回不可变新实例。
     *
     * <p>语义对齐 V1 {@code mergeCrossLayer}：能力位 OR，一次请求仅执行一次，由 dispatcher 按
     * {@link RouteCapability#executionOrder()} 统一编排（DELAY→MODIFY→MOCK→MONITOR）。
     */
    public ApiSpec merge(ApiSpec o) {
        if (o == null) {
            return this;
        }
        Builder b = Builder.copyOf(this);
        // 标量：o 非默认（非空 / 非零）则覆盖（后注册优先）
        if (o.mockStatus != null) {
            b.mockStatus = o.mockStatus;
        }
        if (o.mockBody != null) {
            b.mockBody = o.mockBody;
            b.mockBodyBytes = null;
        }
        if (o.mockBodyBytes != null) {
            b.mockBody = null;
            b.mockBodyBytes = o.mockBodyBytes;
        }
        if (o.mockContentType != null) {
            b.mockContentType = o.mockContentType;
        }
        if (o.mockIntercept) {
            b.mockIntercept = true;
        }
        if (o.modifyMethod != null) {
            b.modifyMethod = o.modifyMethod;
        }
        if (o.delayMs > 0) {
            b.delayMs = o.delayMs;
        }
        if (o.delayMinMs > 0) {
            b.delayMinMs = o.delayMinMs;
        }
        if (o.delayMaxMs > 0) {
            b.delayMaxMs = o.delayMaxMs;
        }
        if (o.expectStatus != null) {
            b.expectStatus = o.expectStatus;
        }
        if (o.expectBodyContains != null) {
            b.expectBodyContains = o.expectBodyContains;
        }
        if (o.expectBodyRegex != null) {
            b.expectBodyRegex = o.expectBodyRegex;
        }
        if (o.monitorTimeoutMs != Builder.DEFAULT_MONITOR_TIMEOUT_MS) {
            b.monitorTimeoutMs = o.monitorTimeoutMs;
        }
        if (o.minMatches != Builder.DEFAULT_MIN_MATCHES) {
            b.minMatches = o.minMatches;
        }
        if (o.captureBodyLimitBytes != Builder.DEFAULT_CAPTURE_BODY_LIMIT_BYTES) {
            b.captureBodyLimitBytes = o.captureBodyLimitBytes;
        }
        // 三态：UNSET(null) 不覆盖；UNLIMITED(0) 显式恢复不限次数；LIMITED(n) 覆盖。
        if (o.times != null) {
            b.times = o.times;
        }
        if (o.matchMethod != null) {
            b.matchMethod = o.matchMethod;
        }
        if (o.resourceTypes != null) {
            b.resourceTypes = o.resourceTypes;
        }
        if (o.matchBodyRegex != null) {
            b.matchBodyRegex = o.matchBodyRegex;
        }
        if (o.matchContentType != null) {
            b.matchContentType = o.matchContentType;
        }
        if (o.matchReferrer != null) {
            b.matchReferrer = o.matchReferrer;
        }
        if (o.matchOrigin != null) {
            b.matchOrigin = o.matchOrigin;
        }
        if (o.matchFrameUrl != null) {
            b.matchFrameUrl = o.matchFrameUrl;
        }
        // 集合 / 开关：union 或 OR（后注册优先开启）
        b.mockHeaders.putAll(o.mockHeaders);
        b.mockBodyOps.addAll(o.mockBodyOps);
        b.conditionalReplacements.addAll(o.conditionalReplacements);
        b.requestHeadersToSet.putAll(o.requestHeadersToSet);
        b.requestHeadersToRemove.addAll(o.requestHeadersToRemove);
        b.bodyOps.addAll(o.bodyOps);
        b.jsonPathAssertions.putAll(o.jsonPathAssertions);
        b.formFieldAssertions.putAll(o.formFieldAssertions);
        b.matchHeaders.putAll(o.matchHeaders);
        b.matchQueryParams.putAll(o.matchQueryParams);
        b.disabled.addAll(o.disabled);
        b.record = b.record || o.record;
        b.captureState = mergeCapture(b.captureState, o.captureState);
        b.captureBodyState = mergeBodyCapture(b.captureBodyState, o.captureBodyState);
        b.autoStopOnMatch = b.autoStopOnMatch || o.autoStopOnMatch;
        b.onlyMainFrame = b.onlyMainFrame && o.onlyMainFrame;
        b.onlyApiCall = b.onlyApiCall || o.onlyApiCall;
        return b.build();
    }

    /**
     * 剥离某一能力位（关闭/退役单条能力用）：清空该能力专属字段并加入 disabled。
     *
     * <p>用于注册句柄 close / stop* / 目的达成退役——只撤掉这一能力，同 pattern 其余能力位保留。
     */
    public ApiSpec withoutCapability(RouteCapability cap) {
        Builder b = Builder.copyOf(this);
        b.disabled.add(cap);
        switch (cap) {
            case MOCK:
                b.mockStatus = null;
                b.mockBody = null;
                b.mockBodyBytes = null;
                b.mockContentType = null;
                b.mockHeaders.clear();
                b.mockIntercept = false;
                b.mockBodyOps.clear();
                b.conditionalReplacements.clear();
                break;
            case MODIFY_REQUEST:
                b.requestHeadersToSet.clear();
                b.requestHeadersToRemove.clear();
                b.bodyOps.clear();
                b.modifyMethod = null;
                break;
            case DELAY:
                b.delayMs = 0;
                b.delayMinMs = 0;
                b.delayMaxMs = 0;
                break;
            case MONITOR:
                b.expectStatus = null;
                b.jsonPathAssertions.clear();
                b.expectBodyContains = null;
                b.expectBodyRegex = null;
                b.formFieldAssertions.clear();
                break;
            default:
                break;
        }
        return b.build();
    }

    public String pattern() {
        return pattern;
    }

    public RouteCapability capability() {
        return capability;
    }

    public Integer mockStatus() {
        return mockStatus;
    }

    public String mockBody() {
        return mockBody;
    }

    /** 二进制 Mock 响应体（<b>副本</b>；未设置时 null）。 */
    public byte[] mockBodyBytes() {
        return mockBodyBytes == null ? null : mockBodyBytes.clone();
    }

    /**
     * 字节体长度（<b>不拷贝数组</b>）。供只读语义处（证据描述等）取长度，
     * 避免为了一行日志多克隆一份大数组。
     *
     * @return 字节数；未设置字节体时为 0
     */
    public int mockBodyBytesLength() {
        return mockBodyBytes == null ? 0 : mockBodyBytes.length;
    }

    public String mockContentType() {
        return mockContentType;
    }

    public Map<String, String> mockHeaders() {
        return mockHeaders;
    }

    public boolean mockIntercept() {
        return mockIntercept;
    }

    public List<BodyOp> mockBodyOps() {
        return mockBodyOps;
    }

    public List<BodyOp> bodyOps() {
        return bodyOps;
    }

    public String modifyMethod() {
        return modifyMethod;
    }

    public long delayMinMs() {
        return delayMinMs;
    }

    public long delayMaxMs() {
        return delayMaxMs;
    }

    public boolean recordEnabled() {
        return record;
    }

    public boolean captureEnabled() {
        return captureState.enabled;
    }

    /**
     * 采集是否<b>当前生效</b>：显式 {@code .capture(...)} 恒生效；由 {@code .monitor()} 默认带来的
     * 采集在 MONITOR 能力被停止后失效 —— {@code stopMonitor} 的语义是"停止观测该 pattern"，
     * 不该残留采集（否则规则仍会抢请求、仍产生采集记录）。
     *
     * <p>活跃位判定（{@code RouteDispatcher}）与采集闸门（{@code CaptureSink}）统一用本方法，
     * 避免"两处各判一套"。
     */
    public boolean captureActive() {
        return captureState.enabled && (!captureState.implicit || !isStopped(RouteCapability.MONITOR));
    }

    /** 采集是否由 {@code .monitor()} 默认带来（未被显式设置过）。 */
    public boolean captureImplicit() {
        return captureState.implicit;
    }

    /**
     * 调用方是否<b>显式关闭</b>了采集（{@code .capture(false)}）—— 采集判定的最高优先级，
     * 压过主渠道 MONITOR 默认与全局 {@code route.capture.all.type=true}。
     */
    public boolean captureExplicitlyOff() {
        return captureState.explicitlyOff;
    }

    public boolean captureBodyEnabled() {
        return captureBodyState.enabled;
    }

    /** 逐规则是否显式关闭了响应体采集（{@code .captureBody(false)}）；优先于全局默认开关。 */
    public boolean captureBodyExplicitlyOff() {
        return captureBodyState.explicitlyOff;
    }

    public int captureBodyLimitBytes() {
        return captureBodyLimitBytes;
    }

    public boolean autoStopOnMatch() {
        return autoStopOnMatch;
    }

    public int minMatches() {
        return minMatches;
    }

    public List<ConditionalField> conditionalReplacements() {
        return conditionalReplacements;
    }

    public Map<String, String> requestHeadersToSet() {
        return requestHeadersToSet;
    }

    public Set<String> requestHeadersToRemove() {
        return requestHeadersToRemove;
    }

    public long delayMs() {
        return delayMs;
    }

    public Integer expectStatus() {
        return expectStatus;
    }

    public Map<String, Object> jsonPathAssertions() {
        return jsonPathAssertions;
    }

    public String expectBodyContains() {
        return expectBodyContains;
    }

    public String expectBodyRegex() {
        return expectBodyRegex;
    }

    public Map<String, String> formFieldAssertions() {
        return formFieldAssertions;
    }

    /** 是否配置了任何 body 级断言（决定响应是否需读 body）。 */
    public boolean hasBodyAssertions() {
        return !jsonPathAssertions.isEmpty() || expectBodyContains != null
                || expectBodyRegex != null || !formFieldAssertions.isEmpty();
    }

    public long monitorTimeoutMs() {
        return monitorTimeoutMs;
    }

    public Integer times() {
        return times;
    }

    /** 三态视图：区分未设置 / 显式不限 / 有限次数。 */
    public TimesMode timesMode() {
        return times == null ? TimesMode.UNSET : (times == 0 ? TimesMode.UNLIMITED : TimesMode.LIMITED);
    }

    /**
     * 传给 Playwright 原生 {@code RouteOptions.times} 的值：仅有限次数为非 null。
     * UNSET 与 UNLIMITED 均返回 null（原生默认不限次数）——两者在驱动层行为一致，
     * 但在规则合并层保持独立状态（见 {@link #timesMode()}）。
     */
    public Integer nativeTimes() {
        return times == null || times == 0 ? null : times;
    }

    public String matchMethod() {
        return matchMethod;
    }

    public Set<String> resourceTypes() {
        return resourceTypes;
    }

    public Map<String, String> matchHeaders() {
        return matchHeaders;
    }

    public Map<String, String> matchQueryParams() {
        return matchQueryParams;
    }

    public String matchBodyRegex() {
        return matchBodyRegex;
    }

    public String matchContentType() {
        return matchContentType;
    }

    public String matchReferrer() {
        return matchReferrer;
    }

    public String matchOrigin() {
        return matchOrigin;
    }

    public String matchFrameUrl() {
        return matchFrameUrl;
    }

    public boolean onlyMainFrame() {
        return onlyMainFrame;
    }

    public boolean onlyApiCall() {
        return onlyApiCall;
    }

    public static Builder builder(String pattern, RouteCapability capability) {
        return new Builder(pattern, capability);
    }

    /**
     * 流式构建器。所有参数方法均返回本构建器，规则构建完成后由 {@link #build()} 冻结。
     *
     * <p><b>线程约束</b>：构建器<b>非线程安全</b>，且不可被多条 DSL 链共享 —— 每次
     * {@code RouteDsl.on(...).api(...)} 都会新建独立实例（见 {@link #builder(String, RouteCapability)}）。
     * 跨线程并发调用参数方法（尤其两个 Mock 体通道的"后写生效"两步）会得到不确定结果，
     * 甚至让 {@link #build()} 看到互相矛盾的状态而抛 {@link IllegalArgumentException}。
     */
    public static final class Builder {
        private final String pattern;
        private final RouteCapability capability;
        private final Set<RouteCapability> disabled = new LinkedHashSet<>();
        private Integer mockStatus;
        private String mockBody;
        private byte[] mockBodyBytes;
        private String mockContentType;
        private final Map<String, String> mockHeaders = new LinkedHashMap<>();
        private boolean mockIntercept;
        private final List<BodyOp> mockBodyOps = new ArrayList<>();
        private final List<ConditionalField> conditionalReplacements = new ArrayList<>();
        private final Map<String, String> requestHeadersToSet = new LinkedHashMap<>();
        private final Set<String> requestHeadersToRemove = new LinkedHashSet<>();
        private final List<BodyOp> bodyOps = new ArrayList<>();
        private String modifyMethod;
        private long delayMs;
        private long delayMinMs;
        private long delayMaxMs;
        private Integer expectStatus;
        private final Map<String, Object> jsonPathAssertions = new LinkedHashMap<>();
        private String expectBodyContains;
        private String expectBodyRegex;
        private final Map<String, String> formFieldAssertions = new LinkedHashMap<>();
        /** merge 时判定"非默认"的基准常量（与下方字段初值一致）。 */
        static final long DEFAULT_MONITOR_TIMEOUT_MS = 30_000L;
        static final int DEFAULT_MIN_MATCHES = 1;
        static final int DEFAULT_CAPTURE_BODY_LIMIT_BYTES = 64 * 1024;

        private long monitorTimeoutMs = DEFAULT_MONITOR_TIMEOUT_MS;
        private boolean record = true;
        private boolean autoStopOnMatch;
        private int minMatches = DEFAULT_MIN_MATCHES;
        private CaptureState captureState = CaptureState.DEFAULT;
        private BodyCaptureState captureBodyState = BodyCaptureState.DEFAULT;
        /** 响应体采集上限配置位（64 KiB，与 CaptureLimits.DEFAULT_BODY_LIMIT_BYTES 对齐）；当前不参与截断。 */
        private int captureBodyLimitBytes = DEFAULT_CAPTURE_BODY_LIMIT_BYTES;
        private Integer times;
        private String matchMethod;
        private Set<String> resourceTypes;
        private final Map<String, String> matchHeaders = new LinkedHashMap<>();
        private final Map<String, String> matchQueryParams = new LinkedHashMap<>();
        private String matchBodyRegex;
        private String matchContentType;
        private String matchReferrer;
        private String matchOrigin;
        private String matchFrameUrl;
        private boolean onlyMainFrame = true;
        private boolean onlyApiCall;

        /** 显式能力位（供 DSL 门面做参数归属校验；合并/剥离时的多能力状态仍由各字段与 disabled 表达）。 */
        public RouteCapability capability() {
            return capability;
        }

        private Builder(String pattern, RouteCapability capability) {
            if (pattern == null || pattern.isEmpty()) {
                throw new IllegalArgumentException("pattern must not be empty");
            }
            this.pattern = pattern;
            this.capability = capability;
        }

        /** 从既有规则拷贝全部字段（合并 / 剥离能力的实现基础）。 */
        private Builder(ApiSpec s) {
            this.pattern = s.pattern;
            this.capability = s.capability;
            this.disabled.addAll(s.disabled);
            this.mockStatus = s.mockStatus;
            this.mockBody = s.mockBody;
            this.mockContentType = s.mockContentType;
            this.mockHeaders.putAll(s.mockHeaders);
            this.mockIntercept = s.mockIntercept;
            this.mockBodyOps.addAll(s.mockBodyOps);
            this.conditionalReplacements.addAll(s.conditionalReplacements);
            this.requestHeadersToSet.putAll(s.requestHeadersToSet);
            this.requestHeadersToRemove.addAll(s.requestHeadersToRemove);
            this.bodyOps.addAll(s.bodyOps);
            this.modifyMethod = s.modifyMethod;
            this.delayMs = s.delayMs;
            this.delayMinMs = s.delayMinMs;
            this.delayMaxMs = s.delayMaxMs;
            this.expectStatus = s.expectStatus;
            this.jsonPathAssertions.putAll(s.jsonPathAssertions);
            this.expectBodyContains = s.expectBodyContains;
            this.expectBodyRegex = s.expectBodyRegex;
            this.formFieldAssertions.putAll(s.formFieldAssertions);
            this.monitorTimeoutMs = s.monitorTimeoutMs;
            this.record = s.record;
            this.autoStopOnMatch = s.autoStopOnMatch;
            this.minMatches = s.minMatches;
            this.captureState = s.captureState;
            this.captureBodyState = s.captureBodyState;
            this.captureBodyLimitBytes = s.captureBodyLimitBytes;
            this.times = s.times;
            this.matchMethod = s.matchMethod;
            this.resourceTypes = s.resourceTypes == null ? null : new LinkedHashSet<>(s.resourceTypes);
            this.matchHeaders.putAll(s.matchHeaders);
            this.matchQueryParams.putAll(s.matchQueryParams);
            this.matchBodyRegex = s.matchBodyRegex;
            this.matchContentType = s.matchContentType;
            this.matchReferrer = s.matchReferrer;
            this.matchOrigin = s.matchOrigin;
            this.matchFrameUrl = s.matchFrameUrl;
            this.onlyMainFrame = s.onlyMainFrame;
            this.onlyApiCall = s.onlyApiCall;
        }

        /** 拷贝构造入口（合并 / 剥离用）。 */
        public static Builder copyOf(ApiSpec s) {
            return new Builder(s);
        }

        // ── MOCK ──
        public Builder mockStatus(int status) {
            this.mockStatus = status;
            return this;
        }

        public Builder mockBody(String body) {
            this.mockBody = body;
            return this;
        }

        /**
         * 二进制 Mock 响应体（<b>字节保真</b>；与 {@link #mockBody(String)} 互斥，见 {@code build()}）。
         *
         * @param bodyBytes 原始响应体字节（构造 ApiSpec 时会做防御性拷贝）
         */
        public Builder mockBodyBytes(byte[] bodyBytes) {
            // 入口即拷贝：不持有调用方数组（静态分析 EI_EXPOSE_REP2 会拦"存外部可变对象"）
            this.mockBodyBytes = bodyBytes == null ? null : bodyBytes.clone();
            return this;
        }

        public Builder mockContentType(String contentType) {
            this.mockContentType = contentType;
            return this;
        }

        public Builder mockHeader(String name, String value) {
            this.mockHeaders.put(name, value);
            return this;
        }

        /** 显式拦截真实响应（与静态 mockBody 互斥，互斥在 build 时校验）。 */
        public Builder mockIntercept(boolean intercept) {
            this.mockIntercept = intercept;
            return this;
        }

        /** 添加响应体操作 SET（内容类型感知：JSONPath / XPath / 表单键 / 字面串）。 */
        public Builder mockReplacement(String path, Object value) {
            return mockBodyOp(new BodyOp(BodyOp.BodyOpType.SET, path, value));
        }

        /** 添加响应体操作 ADD（JSON 数组追加 / 表单追加键）。 */
        public Builder mockAdd(String path, Object value) {
            return mockBodyOp(new BodyOp(BodyOp.BodyOpType.ADD, path, value));
        }

        /** 添加响应体操作 REMOVE（JSON 路径删除 / 表单删除键）。 */
        public Builder mockRemove(String path) {
            return mockBodyOp(new BodyOp(BodyOp.BodyOpType.REMOVE, path, null));
        }

        private Builder mockBodyOp(BodyOp op) {
            if (op.path() == null || op.path().isEmpty()) {
                throw new IllegalArgumentException("response body op path must not be empty");
            }
            this.mockBodyOps.add(op);
            return this;
        }

        public Builder mockReplacements(Map<String, Object> replacements) {
            if (replacements != null) {
                for (Map.Entry<String, Object> e : replacements.entrySet()) {
                    mockReplacement(e.getKey(), e.getValue());
                }
            }
            return this;
        }

        /** 添加条件字段修改（when...thenSet；仅 JSON 响应生效）。 */
        public Builder conditionalReplacement(ConditionalField field) {
            this.conditionalReplacements.add(field);
            return this;
        }

        // ── MODIFY_REQUEST ──
        public Builder setRequestHeader(String name, String value) {
            this.requestHeadersToSet.put(name, value);
            return this;
        }

        public Builder removeRequestHeader(String name) {
            this.requestHeadersToRemove.add(name);
            return this;
        }

        /** 修改请求 HTTP 方法（resume(options.setMethod) 单请求实现，对齐官方 ResumeOptions 能力）。 */
        public Builder modifyMethod(String method) {
            if (method == null || method.isBlank()) {
                throw new IllegalArgumentException("method must not be blank");
            }
            this.modifyMethod = method;
            return this;
        }

        // ── MODIFY_REQUEST body 级修改 ──
        public Builder bodySet(String path, Object value) {
            this.bodyOps.add(new BodyOp(BodyOp.BodyOpType.SET, path, value));
            return this;
        }

        public Builder bodyAdd(String path, Object value) {
            this.bodyOps.add(new BodyOp(BodyOp.BodyOpType.ADD, path, value));
            return this;
        }

        public Builder bodyRemove(String path) {
            this.bodyOps.add(new BodyOp(BodyOp.BodyOpType.REMOVE, path, null));
            return this;
        }

        // ── DELAY ──
        public Builder delayMs(long delayMs) {
            if (delayMs < 0) {
                throw new IllegalArgumentException("delayMs must be >= 0");
            }
            this.delayMs = delayMs;
            return this;
        }

        /** 启用随机延迟区间（毫秒）；实际延迟在 [min, max] 内随机（对齐现有 RouteDsl.randomDelay）。 */
        public Builder randomDelayMs(long minMs, long maxMs) {
            if (minMs < 0 || maxMs < 0 || minMs > maxMs) {
                throw new IllegalArgumentException(
                        "randomDelay requires 0 <= minMs <= maxMs, got: [" + minMs + ", " + maxMs + "]");
            }
            this.delayMinMs = minMs;
            this.delayMaxMs = maxMs;
            return this;
        }

        // ── MONITOR ──
        public Builder expectStatus(int status) {
            this.expectStatus = status;
            return this;
        }

        public Builder expectJsonPath(String jsonPath, Object expectedValue) {
            if (jsonPath == null || jsonPath.isEmpty()) {
                throw new IllegalArgumentException("jsonPath must not be empty");
            }
            this.jsonPathAssertions.put(jsonPath, expectedValue);
            return this;
        }

        public Builder expectBodyContains(String substring) {
            if (substring == null || substring.isEmpty()) {
                throw new IllegalArgumentException("substring must not be empty");
            }
            this.expectBodyContains = substring;
            return this;
        }

        public Builder expectBodyRegex(String regex) {
            if (regex == null || regex.isEmpty()) {
                throw new IllegalArgumentException("regex must not be empty");
            }
            this.expectBodyRegex = regex;
            return this;
        }

        public Builder expectFormField(String key, String value) {
            if (key == null || key.isEmpty()) {
                throw new IllegalArgumentException("form field key must not be empty");
            }
            this.formFieldAssertions.put(key, value);
            return this;
        }

        public Builder monitorTimeoutMs(long timeoutMs) {
            if (timeoutMs < 0) {
                throw new IllegalArgumentException("timeoutMs must be >= 0 (0=never timeout, aligned with existing RouteDsl.timeout(0) semantics)");
            }
            this.monitorTimeoutMs = timeoutMs;
            return this;
        }

        /** 是否记录请求/响应信息（对齐现有 RouteDsl.record，默认 true）。 */
        public Builder record(boolean enable) {
            this.record = enable;
            return this;
        }

        /** 目标匹配后是否自动停止监控（对齐现有 RouteDsl.autoStopOnMatch，默认 false=持续）。 */
        public Builder autoStopOnMatch(boolean autoStop) {
            this.autoStopOnMatch = autoStop;
            return this;
        }

        /** 最小匹配次数（与 autoStopOnMatch 配合；达到后停止断言，默认 1）。 */
        public Builder minMatches(int minMatches) {
            if (minMatches <= 0) {
                throw new IllegalArgumentException("minMatches must be > 0");
            }
            this.minMatches = minMatches;
            return this;
        }

        // ── CAPTURE（横切采集，与能力正交）──
        /** 开启该 pattern 的 API 信息采集（请求/响应快照；dumpCaptured 消费）。 */
        public Builder capture(boolean enable) {
            // 显式设置 ⇒ 采集与 MONITOR 生命周期解耦；显式关最高优先级（压过全局 allTypes）
            this.captureState = enable ? CaptureState.EXPLICIT_ON : CaptureState.EXPLICIT_OFF;
            return this;
        }

        /**
         * {@code .monitor()} 段的默认采集：置 true 并标记为<b>隐式</b>
         * （随 MONITOR 能力停止而失效，见 {@link ApiSpec#captureActive()}）。
         */
        public Builder captureByMonitorDefault() {
            this.captureState = CaptureState.MONITOR_DEFAULT;
            return this;
        }

        /**
         * 是否采集响应体（默认由全局 {@code route.capture.body.default} 决定；本开关为逐规则意图）。
         * 显式 {@code .captureBody(false)} 优先于全局默认，关掉该规则的响应体采集。
         */
        public Builder captureBody(boolean enable) {
            this.captureBodyState = enable ? BodyCaptureState.ON : BodyCaptureState.OFF;
            return this;
        }

        /** 响应体采集上限配置位（字节）；当前运行时整份保留响应体，本参数不参与截断。 */
        public Builder captureBodyLimitBytes(int limit) {
            if (limit <= 0) {
                throw new IllegalArgumentException("captureBodyLimitBytes must be > 0");
            }
            this.captureBodyLimitBytes = limit;
            return this;
        }

        // ── 匹配条件 ──
        public Builder matchMethod(String method) {
            this.matchMethod = method;
            return this;
        }

        public Builder resourceTypes(String types) {
            if (types == null || types.trim().isEmpty()) {
                throw new IllegalArgumentException("types must not be empty");
            }
            LinkedHashSet<String> set = new LinkedHashSet<>();
            for (String t : types.split(",")) {
                String trimmed = t.trim();
                if (!trimmed.isEmpty()) {
                    set.add(trimmed);
                }
            }
            this.resourceTypes = set;
            return this;
        }

        /** 仅匹配 XHR 请求。 */
        public Builder onlyXhr() {
            return resourceTypes("xhr");
        }

        /** 仅匹配 Fetch 请求。 */
        public Builder onlyFetch() {
            return resourceTypes("fetch");
        }

        /** 仅匹配 API 调用（xhr + fetch）。 */
        public Builder onlyApi() {
            return resourceTypes("xhr,fetch");
        }

        public Builder matchHeader(String key, String value) {
            this.matchHeaders.put(key, value);
            return this;
        }

        public Builder matchQuery(String key, String value) {
            this.matchQueryParams.put(key, value);
            return this;
        }

        public Builder matchBodyRegex(String regex) {
            this.matchBodyRegex = regex;
            return this;
        }

        public Builder matchContentType(String contentType) {
            this.matchContentType = contentType;
            return this;
        }

        public Builder matchReferrer(String referrer) {
            this.matchReferrer = referrer;
            return this;
        }

        public Builder matchOrigin(String origin) {
            this.matchOrigin = origin;
            return this;
        }

        public Builder matchFrameUrl(String frameUrl) {
            this.matchFrameUrl = frameUrl;
            return this;
        }

        public Builder onlyMainFrame(boolean onlyMainFrame) {
            this.onlyMainFrame = onlyMainFrame;
            return this;
        }

        /** 允许匹配所有 Frame（包括 iframe/worker）。 */
        public Builder allowAllFrames() {
            this.onlyMainFrame = false;
            return this;
        }

        public Builder onlyApiCall(boolean apiOnly) {
            this.onlyApiCall = apiOnly;
            return this;
        }

        /** 允许匹配所有类型请求（含导航、静态资源、iframe）。 */
        public Builder allowAllRequests() {
            this.onlyApiCall = false;
            this.onlyMainFrame = false;
            return this;
        }

        // ── 公共 ──
        public Builder times(int times) {
            if (times < 0) {
                throw new IllegalArgumentException("times must be >= 0 (0=explicit unlimited, >0=limited)");
            }
            // 0 必须保留：合并时显式覆盖旧的有限次数，恢复不限次数；null 仅表示从未调用过 times()。
            this.times = times;
            return this;
        }

        public ApiSpec build() {
            if (mockIntercept && (mockBody != null || mockBodyBytes != null || mockStatus != null
                    || !mockHeaders.isEmpty())) {
                throw new IllegalArgumentException("interceptResponse() conflicts with static mock body/status/headers; "
                        + "use mockBodyFromFile() + replaceField() for static-body field replacement");
            }
            if (mockBody != null && mockBodyBytes != null) {
                throw new IllegalArgumentException("mockBody(String) and mockBodyBytes(byte[]) are mutually "
                        + "exclusive; declare exactly one mock response body");
            }
            return new ApiSpec(this);
        }
    }
}
