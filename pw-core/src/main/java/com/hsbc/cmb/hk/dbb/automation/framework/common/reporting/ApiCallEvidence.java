package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 一次 API 调用的<b>原始证据</b>（迁移比对专用，未脱敏）。
 *
 * <p>与 {@link ApiOperationRecord} 的分工：后者是「报告展示用的脱敏记录」，正文只有 512 字符预览；
 * 本类是「比对用的完整证据」，正文以完整原文携带，落盘形状（sidecar 哈希 / 长度 / 预览）由
 * {@code pw-reports} 侧的 sink 决定，本类不认识文件系统、不认识脱敏闸门。</p>
 *
 * <p>不可变：所有字段 final、无 setter；Map 在 <b>Builder 入口</b>做防御性副本（{@link #copyOf(Map)}），
 * getter 返回只读视图（{@link #view(Map)}）。与 {@link ApiOperationRecord} 同一套处理方式，
 * 避免 SpotBugs {@code EI_EXPOSE_REP} 逐个打抑制注解。</p>
 *
 * <p><b>正文不在此处截断</b>：{@code requestBody} / {@code responseBody} 是完整原文；
 * 需要预览时由消费方按配置自行截取。</p>
 */
public final class ApiCallEvidence {

    // 标识
    private final String caseId;
    /** 稳定逻辑键：迁移跨轮配对用；缺省为空时消费方回退到 caseId。 */
    private final String logicalCaseKey;
    private final String stepId;
    private final int occurrenceIndex;
    private final String entityName;
    private final String method;
    private final String basePath;
    private final String endpoint;
    private final String url;
    private final String kind;

    // Host
    private final String baseUri;

    // 请求
    private final Map<String, String> requestHeaders;
    private final Map<String, String> pathParams;
    private final Map<String, String> queryParams;
    private final Map<String, String> formParams;
    private final Map<String, String> cookies;
    private final String requestBody;

    // 响应
    /** 用例期望的 HTTP 状态码（未声明断言为 null）；属于测试结果轴，不参与比对差异分类。 */
    private final Integer expectedStatus;
    private final int responseCode;
    private final String status;
    private final String error;
    private final Map<String, String> responseHeaders;
    private final Map<String, String> responseCookies;
    private final String responseBody;

    /** Cookie 结构位：{@code request.<name>|response.<name>} → 排序后的属性名逗号串（不含值）。 */
    private final Map<String, String> cookieAttributes;

    // 代理 / 性能
    private final String proxyHost;
    private final String proxySchema;
    private final int proxyPort;
    private final long elapsedMs;
    /** 请求发出/响应返回的墙上时间（ISO-8601 UTC）；跨进程比对时用来对时间轴，不参与差异判定。 */
    private final String startedAt;
    private final String finishedAt;

    // 采集元数据
    private final String captureError;

    /** 代码内声明的 per-API 比对策略；缺省为空，旧调用方零感知。 */
    private final ApiComparisonPolicy comparisonPolicy;

    private ApiCallEvidence(Builder b) {
        this.caseId = b.caseId;
        this.logicalCaseKey = b.logicalCaseKey;
        this.stepId = b.stepId;
        this.occurrenceIndex = b.occurrenceIndex;
        this.entityName = b.entityName;
        this.method = b.method;
        this.basePath = b.basePath;
        this.endpoint = b.endpoint;
        this.url = b.url;
        this.kind = b.kind;
        this.baseUri = b.baseUri;
        this.requestHeaders = b.requestHeaders;
        this.pathParams = b.pathParams;
        this.queryParams = b.queryParams;
        this.formParams = b.formParams;
        this.cookies = b.cookies;
        this.requestBody = b.requestBody;
        this.expectedStatus = b.expectedStatus;
        this.responseCode = b.responseCode;
        this.status = b.status;
        this.error = b.error;
        this.responseHeaders = b.responseHeaders;
        this.responseCookies = b.responseCookies;
        this.responseBody = b.responseBody;
        this.cookieAttributes = b.cookieAttributes;
        this.proxyHost = b.proxyHost;
        this.proxySchema = b.proxySchema;
        this.proxyPort = b.proxyPort;
        this.elapsedMs = b.elapsedMs;
        this.startedAt = b.startedAt;
        this.finishedAt = b.finishedAt;
        this.captureError = b.captureError;
        this.comparisonPolicy = b.comparisonPolicy == null ? ApiComparisonPolicy.empty() : b.comparisonPolicy;
    }

    /** Builder 入口的防御性副本：调用方后续改动源 Map 不会影响已构建对象。 */
    private static Map<String, String> copyOf(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /** getter 契约：调用方拿到的引用不可改（字段本身已是不可变副本，这里再包一层让契约显式）。 */
    private static Map<String, String> view(Map<String, String> source) {
        return source == null || source.isEmpty() ? Map.of() : Collections.unmodifiableMap(source);
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getCaseId() {
        return caseId;
    }

    public String getLogicalCaseKey() {
        return logicalCaseKey;
    }

    public String getStepId() {
        return stepId;
    }

    public int getOccurrenceIndex() {
        return occurrenceIndex;
    }

    public String getEntityName() {
        return entityName;
    }

    public String getMethod() {
        return method;
    }

    public String getBasePath() {
        return basePath;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getUrl() {
        return url;
    }

    public String getKind() {
        return kind;
    }

    public String getBaseUri() {
        return baseUri;
    }

    public Map<String, String> getRequestHeaders() {
        return view(requestHeaders);
    }

    public Map<String, String> getPathParams() {
        return view(pathParams);
    }

    public Map<String, String> getQueryParams() {
        return view(queryParams);
    }

    public Map<String, String> getFormParams() {
        return view(formParams);
    }

    public Map<String, String> getCookies() {
        return view(cookies);
    }

    public String getRequestBody() {
        return requestBody;
    }

    public Integer getExpectedStatus() {
        return expectedStatus;
    }

    public int getResponseCode() {
        return responseCode;
    }

    public String getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    public Map<String, String> getResponseHeaders() {
        return view(responseHeaders);
    }

    public Map<String, String> getResponseCookies() {
        return view(responseCookies);
    }

    public String getResponseBody() {
        return responseBody;
    }

    public Map<String, String> getCookieAttributes() {
        return view(cookieAttributes);
    }

    public String getProxyHost() {
        return proxyHost;
    }

    public String getProxySchema() {
        return proxySchema;
    }

    public int getProxyPort() {
        return proxyPort;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public String getStartedAt() {
        return startedAt;
    }

    public String getFinishedAt() {
        return finishedAt;
    }

    public String getCaptureError() {
        return captureError;
    }

    public ApiComparisonPolicy getComparisonPolicy() {
        return comparisonPolicy;
    }

    /** 可复用构造器：sink 需要补 {@code captureError} 时经 {@link #toBuilder()} 派生新实例。 */
    public Builder toBuilder() {
        Builder b = new Builder();
        b.caseId = caseId;
        b.logicalCaseKey = logicalCaseKey;
        b.stepId = stepId;
        b.occurrenceIndex = occurrenceIndex;
        b.entityName = entityName;
        b.method = method;
        b.basePath = basePath;
        b.endpoint = endpoint;
        b.url = url;
        b.kind = kind;
        b.baseUri = baseUri;
        b.requestHeaders = requestHeaders;
        b.pathParams = pathParams;
        b.queryParams = queryParams;
        b.formParams = formParams;
        b.cookies = cookies;
        b.requestBody = requestBody;
        b.expectedStatus = expectedStatus;
        b.responseCode = responseCode;
        b.status = status;
        b.error = error;
        b.responseHeaders = responseHeaders;
        b.responseCookies = responseCookies;
        b.responseBody = responseBody;
        b.cookieAttributes = cookieAttributes;
        b.proxyHost = proxyHost;
        b.proxySchema = proxySchema;
        b.proxyPort = proxyPort;
        b.elapsedMs = elapsedMs;
        b.startedAt = startedAt;
        b.finishedAt = finishedAt;
        b.captureError = captureError;
        b.comparisonPolicy = comparisonPolicy;
        return b;
    }

    @Override
    public String toString() {
        return "ApiCallEvidence{" + method + " " + baseUri + basePath + endpoint
                + ", caseId=" + caseId + ", occurrence=" + occurrenceIndex
                + ", status=" + status + ", responseCode=" + responseCode
                + ", expectedStatus=" + expectedStatus + '}';
    }

    /** {@link ApiCallEvidence} 构造器；所有 Map 入参 null 安全，入口做防御性副本。 */
    public static final class Builder {
        private String caseId;
        private String logicalCaseKey;
        private String stepId;
        private int occurrenceIndex;
        private String entityName;
        private String method;
        private String basePath;
        private String endpoint;
        private String url;
        private String kind;
        private String baseUri;
        private Map<String, String> requestHeaders = Map.of();
        private Map<String, String> pathParams = Map.of();
        private Map<String, String> queryParams = Map.of();
        private Map<String, String> formParams = Map.of();
        private Map<String, String> cookies = Map.of();
        private String requestBody;
        private Integer expectedStatus;
        private int responseCode;
        private String status;
        private String error;
        private Map<String, String> responseHeaders = Map.of();
        private Map<String, String> responseCookies = Map.of();
        private String responseBody;
        private Map<String, String> cookieAttributes = Map.of();
        private String proxyHost;
        private String proxySchema;
        private int proxyPort;
        private long elapsedMs;
        private String startedAt;
        private String finishedAt;
        private String captureError;
        private ApiComparisonPolicy comparisonPolicy = ApiComparisonPolicy.empty();

        public Builder caseId(String v) {
            this.caseId = v;
            return this;
        }

        public Builder logicalCaseKey(String v) {
            this.logicalCaseKey = v;
            return this;
        }

        public Builder stepId(String v) {
            this.stepId = v;
            return this;
        }

        public Builder occurrenceIndex(int v) {
            this.occurrenceIndex = v;
            return this;
        }

        public Builder entityName(String v) {
            this.entityName = v;
            return this;
        }

        public Builder method(String v) {
            this.method = v;
            return this;
        }

        public Builder basePath(String v) {
            this.basePath = v;
            return this;
        }

        public Builder endpoint(String v) {
            this.endpoint = v;
            return this;
        }

        public Builder url(String v) {
            this.url = v;
            return this;
        }

        public Builder kind(String v) {
            this.kind = v;
            return this;
        }

        public Builder baseUri(String v) {
            this.baseUri = v;
            return this;
        }

        public Builder requestHeaders(Map<String, String> v) {
            this.requestHeaders = copyOf(v);
            return this;
        }

        public Builder pathParams(Map<String, String> v) {
            this.pathParams = copyOf(v);
            return this;
        }

        public Builder queryParams(Map<String, String> v) {
            this.queryParams = copyOf(v);
            return this;
        }

        public Builder formParams(Map<String, String> v) {
            this.formParams = copyOf(v);
            return this;
        }

        public Builder cookies(Map<String, String> v) {
            this.cookies = copyOf(v);
            return this;
        }

        public Builder requestBody(String v) {
            this.requestBody = v;
            return this;
        }

        public Builder expectedStatus(Integer v) {
            this.expectedStatus = v;
            return this;
        }

        public Builder responseCode(int v) {
            this.responseCode = v;
            return this;
        }

        public Builder status(String v) {
            this.status = v;
            return this;
        }

        public Builder error(String v) {
            this.error = v;
            return this;
        }

        public Builder responseHeaders(Map<String, String> v) {
            this.responseHeaders = copyOf(v);
            return this;
        }

        public Builder responseCookies(Map<String, String> v) {
            this.responseCookies = copyOf(v);
            return this;
        }

        public Builder responseBody(String v) {
            this.responseBody = v;
            return this;
        }

        public Builder cookieAttributes(Map<String, String> v) {
            this.cookieAttributes = copyOf(v);
            return this;
        }

        public Builder proxyHost(String v) {
            this.proxyHost = v;
            return this;
        }

        public Builder proxySchema(String v) {
            this.proxySchema = v;
            return this;
        }

        public Builder proxyPort(int v) {
            this.proxyPort = v;
            return this;
        }

        public Builder elapsedMs(long v) {
            this.elapsedMs = v;
            return this;
        }

        public Builder startedAt(String v) {
            this.startedAt = v;
            return this;
        }

        public Builder finishedAt(String v) {
            this.finishedAt = v;
            return this;
        }

        public Builder captureError(String v) {
            this.captureError = v;
            return this;
        }

        public Builder comparisonPolicy(ApiComparisonPolicy v) {
            this.comparisonPolicy = v == null ? ApiComparisonPolicy.empty() : v;
            return this;
        }

        public ApiCallEvidence build() {
            Objects.requireNonNull(method, "method");
            return new ApiCallEvidence(this);
        }
    }
}