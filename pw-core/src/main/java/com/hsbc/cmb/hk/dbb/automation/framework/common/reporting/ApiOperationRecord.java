package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 REST 调用的<b>结构化报告记录</b>（additive-only）。
 *
 * <p>与 {@code apiOperations: List<String>} 的历史管道字符串并行存在：字符串链路继续承载
 * Route Captured / 旧 Serenity 证据，本 DTO 只承载 {@code AbstractRestJob} 主动发出的
 * 请求/响应明细，落到独立的 {@code apiRequests: List<ApiOperationRecord>} 字段。
 *
 * <p>不可变：所有字段 final、无 setter；Map 在 <b>Builder 入口</b>做防御性副本（{@link #copyOf(Map)}），
 * getter 返回只读视图（{@link #view(Map)}），调用方既拿不到内部集合、也不影响已构建对象。
 * 不含运行时对象（如 RestAssured {@code ValidatableResponse}），Jackson 可直接序列化为基础字段。
 * null 安全：所有 Map / 字符串字段允许 {@code null}，序列化时由报告侧按 NON_NULL 省略。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ApiOperationRecord {

    private final String kind;
    private final String entityName;
    private final String method;
    private final String baseUri;
    private final String basePath;
    private final String endpoint;
    private final String url;
    private final String status;
    private final String error;
    private final String proxyHost;
    private final String proxySchema;
    private final Integer proxyPort;
    private final int responseCode;
    private final long elapsedMs;
    private final String requestBody;
    private final String responseBody;
    private final Map<String, String> pathParams;
    private final Map<String, String> queryParams;
    private final Map<String, String> formParams;
    private final Map<String, String> cookies;
    private final Map<String, String> requestHeaders;
    private final Map<String, String> responseHeaders;
    private final Map<String, String> responseCookies;

    private ApiOperationRecord(Builder builder) {
        this.kind = builder.kind;
        this.entityName = builder.entityName;
        this.method = builder.method;
        this.baseUri = builder.baseUri;
        this.basePath = builder.basePath;
        this.endpoint = builder.endpoint;
        this.url = builder.url;
        this.status = builder.status;
        this.error = builder.error;
        this.proxyHost = builder.proxyHost;
        this.proxySchema = builder.proxySchema;
        this.proxyPort = builder.proxyPort;
        this.responseCode = builder.responseCode;
        this.elapsedMs = builder.elapsedMs;
        this.requestBody = builder.requestBody;
        this.responseBody = builder.responseBody;
        this.pathParams = builder.pathParams;
        this.queryParams = builder.queryParams;
        this.formParams = builder.formParams;
        this.cookies = builder.cookies;
        this.requestHeaders = builder.requestHeaders;
        this.responseHeaders = builder.responseHeaders;
        this.responseCookies = builder.responseCookies;
    }

    /**
     * Jackson 反序列化用的<b>静态全参工厂</b>：字段仍全 final、无 setter，
     * 供 ReportServer / ManualCaseRecorder 读回含 apiRequests 的历史 JSON。
     */
    @JsonCreator
    public static ApiOperationRecord fromJson(
            @JsonProperty("kind") String kind,
            @JsonProperty("entityName") String entityName,
            @JsonProperty("method") String method,
            @JsonProperty("baseUri") String baseUri,
            @JsonProperty("basePath") String basePath,
            @JsonProperty("endpoint") String endpoint,
            @JsonProperty("url") String url,
            @JsonProperty("status") String status,
            @JsonProperty("error") String error,
            @JsonProperty("proxyHost") String proxyHost,
            @JsonProperty("proxySchema") String proxySchema,
            @JsonProperty("proxyPort") Integer proxyPort,
            @JsonProperty("responseCode") int responseCode,
            @JsonProperty("elapsedMs") long elapsedMs,
            @JsonProperty("requestBody") String requestBody,
            @JsonProperty("responseBody") String responseBody,
            @JsonProperty("pathParams") Map<String, String> pathParams,
            @JsonProperty("queryParams") Map<String, String> queryParams,
            @JsonProperty("formParams") Map<String, String> formParams,
            @JsonProperty("cookies") Map<String, String> cookies,
            @JsonProperty("requestHeaders") Map<String, String> requestHeaders,
            @JsonProperty("responseHeaders") Map<String, String> responseHeaders,
            @JsonProperty("responseCookies") Map<String, String> responseCookies) {
        return builder()
                .kind(kind)
                .entityName(entityName)
                .method(method)
                .baseUri(baseUri)
                .basePath(basePath)
                .endpoint(endpoint)
                .url(url)
                .status(status)
                .error(error)
                .proxyHost(proxyHost)
                .proxySchema(proxySchema)
                .proxyPort(proxyPort)
                .responseCode(responseCode)
                .elapsedMs(elapsedMs)
                .requestBody(requestBody)
                .responseBody(responseBody)
                .pathParams(pathParams)
                .queryParams(queryParams)
                .formParams(formParams)
                .cookies(cookies)
                .requestHeaders(requestHeaders)
                .responseHeaders(responseHeaders)
                .responseCookies(responseCookies)
                .build();
    }

    /** 创建 builder（全参构造的替代，避免 20+ 个位置参数漂移）。 */
    public static Builder builder() {
        return new Builder();
    }

    private static Map<String, String> copyOf(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * getter 对外返回的只读视图：7 个 Map 字段统一走这里。
     *
     * <p>字段本身已经是 {@link #copyOf(Map)} 产生的不可变副本，但字段类型是 {@code Map}，
     * 直接 return 会被 SpotBugs 判为 {@code EI_EXPOSE_REP}（返回内部可变集合）。包一层
     * {@code unmodifiableMap} 让"调用方拿到的引用不能改"成为 API 契约的一部分，
     * 而不是靠逐个 getter 打抑制注解（同类问题统一处理，新加 Map 字段也走同一入口）。</p>
     */
    private static Map<String, String> view(Map<String, String> map) {
        return Collections.unmodifiableMap(map == null ? Map.of() : map);
    }

    public String getKind() {
        return kind;
    }

    public String getEntityName() {
        return entityName;
    }

    public String getMethod() {
        return method;
    }

    public String getBaseUri() {
        return baseUri;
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

    public String getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    public String getProxyHost() {
        return proxyHost;
    }

    public String getProxySchema() {
        return proxySchema;
    }

    public Integer getProxyPort() {
        return proxyPort;
    }

    public int getResponseCode() {
        return responseCode;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public String getRequestBody() {
        return requestBody;
    }

    public String getResponseBody() {
        return responseBody;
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

    public Map<String, String> getRequestHeaders() {
        return view(requestHeaders);
    }

    public Map<String, String> getResponseHeaders() {
        return view(responseHeaders);
    }

    public Map<String, String> getResponseCookies() {
        return view(responseCookies);
    }

    /** DTO builder：字段与 {@code Entity}（除日志开关 / 运行时响应对象）一一对应。 */
    public static final class Builder {

        private String kind;
        private String entityName;
        private String method;
        private String baseUri;
        private String basePath;
        private String endpoint;
        private String url;
        private String status;
        private String error;
        private String proxyHost;
        private String proxySchema;
        private Integer proxyPort;
        private int responseCode;
        private long elapsedMs;
        private String requestBody;
        private String responseBody;
        private Map<String, String> pathParams;
        private Map<String, String> queryParams;
        private Map<String, String> formParams;
        private Map<String, String> cookies;
        private Map<String, String> requestHeaders;
        private Map<String, String> responseHeaders;
        private Map<String, String> responseCookies;

        private Builder() {
        }

        public Builder kind(String value) {
            this.kind = value;
            return this;
        }

        public Builder entityName(String value) {
            this.entityName = value;
            return this;
        }

        public Builder method(String value) {
            this.method = value;
            return this;
        }

        public Builder baseUri(String value) {
            this.baseUri = value;
            return this;
        }

        public Builder basePath(String value) {
            this.basePath = value;
            return this;
        }

        public Builder endpoint(String value) {
            this.endpoint = value;
            return this;
        }

        public Builder url(String value) {
            this.url = value;
            return this;
        }

        public Builder status(String value) {
            this.status = value;
            return this;
        }

        public Builder error(String value) {
            this.error = value;
            return this;
        }

        public Builder proxyHost(String value) {
            this.proxyHost = value;
            return this;
        }

        public Builder proxySchema(String value) {
            this.proxySchema = value;
            return this;
        }

        public Builder proxyPort(Integer value) {
            this.proxyPort = value;
            return this;
        }

        public Builder responseCode(int value) {
            this.responseCode = value;
            return this;
        }

        public Builder elapsedMs(long value) {
            this.elapsedMs = value;
            return this;
        }

        public Builder requestBody(String value) {
            this.requestBody = value;
            return this;
        }

        public Builder responseBody(String value) {
            this.responseBody = value;
            return this;
        }

        public Builder pathParams(Map<String, String> value) {
            this.pathParams = copyOf(value);
            return this;
        }

        public Builder queryParams(Map<String, String> value) {
            this.queryParams = copyOf(value);
            return this;
        }

        public Builder formParams(Map<String, String> value) {
            this.formParams = copyOf(value);
            return this;
        }

        public Builder cookies(Map<String, String> value) {
            this.cookies = copyOf(value);
            return this;
        }

        public Builder requestHeaders(Map<String, String> value) {
            this.requestHeaders = copyOf(value);
            return this;
        }

        public Builder responseHeaders(Map<String, String> value) {
            this.responseHeaders = copyOf(value);
            return this;
        }

        public Builder responseCookies(Map<String, String> value) {
            this.responseCookies = copyOf(value);
            return this;
        }

        public ApiOperationRecord build() {
            return new ApiOperationRecord(this);
        }
    }
}
