package com.hsbc.cmb.hk.dbb.automation.framework.api.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.api.core.entity.Entity;
import com.hsbc.cmb.hk.dbb.automation.framework.api.host.ApiHostResolver;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 迁移证据投递器（{@code pw-api-core} 侧）。
 *
 * <p>只做三件事：<b>组装 DTO → 补齐标识/结构位 → 交给桥</b>。不脱敏、不落盘、不拼路径，
 * 也不引用 {@code ScrubGate}（不变量 I2/I7：闸门与落盘只存在于 {@code pw-reports}）。</p>
 *
 * <p>异常一律吞掉（{@code debug} 记一条）：采集失败绝不能改变被测 API 的断言结果。</p>
 */
public final class ApiEvidenceEmitter {

    private static final Logger LOGGER = LoggerFactory.getLogger(ApiEvidenceEmitter.class);

    /**
     * 调用序号只属于当前线程上的当前 case：新 case 边界清空，worker 线程遇到新 case 也自动清空。
     *
     * <p>用 ThreadLocal 而不是进程级 Map，避免并行用例互相重置；caseId 变化即清旧计数，
     * 防止没有 L2 边界的异步线程长期累积键。</p>
     */
    private static final ThreadLocal<OccurrenceState> OCCURRENCES =
            ThreadLocal.withInitial(OccurrenceState::new);

    private ApiEvidenceEmitter() {
    }

    /**
     * 组装并投递一条证据。
     *
     * @param entity    已完成的请求实体（含请求/响应正文原文）
     * @param method    HTTP 方法
     * @param url       实际请求 URL
     * @param elapsedMs 耗时
     * @param status    调用状态（成功为响应码字符串，失败为 {@code FAILED}）
     * @param failure   失败异常；{@code null} 表示成功
     */
    public static void emit(Entity entity, String method, String url, long elapsedMs,
                            String status, Throwable failure) {
        emit(entity, method, url, elapsedMs, status, failure, null, null);
    }

    /**
     * 带墙上时间的采集入口：{@code startedAt}/{@code finishedAt} 为 ISO-8601（UTC）。
     * 报告用它们还原"每个 API 何时发出、何时返回"，比对不用它们判差异。
     */
    public static void emit(Entity entity, String method, String url, long elapsedMs,
                            String status, Throwable failure, String startedAt, String finishedAt) {
        try {
            String caseId = caseId();
            String logicalKey = logicalCaseKey(caseId);
            String entityName = entity.getEntityName();
            String basePath = entity.getBasePath();
            String endpoint = entity.getEndpoint();
            int occurrence = nextOccurrence(caseId, entityName, method, basePath, endpoint);
            ApiCallEvidence evidence = ApiCallEvidence.builder()
                    .caseId(caseId)
                    .logicalCaseKey(logicalKey)
                    .stepId(ReportingBridgeRegistry.get().currentStepId())
                    .occurrenceIndex(occurrence)
                    .entityName(entityName)
                    .method(method)
                    .basePath(basePath)
                    .endpoint(endpoint)
                    .url(url)
                    .kind("REST")
                    .baseUri(resolveBaseUri(entity))
                    .requestHeaders(stringMap(entity.getRequestHeaders()))
                    .pathParams(stringMap(entity.getPathParams()))
                    .queryParams(stringMap(entity.getQueryParams()))
                    .formParams(stringMap(entity.getFormParams()))
                    .cookies(stringMap(entity.getCookies()))
                    .requestBody(entity.getRequestPayload())
                    .expectedStatus(entity.getExpectedStatusCode())
                    .responseCode(entity.getResponseCode())
                    .status(status)
                    .error(failure == null ? null : describeFailure(failure))
                    .responseHeaders(stringMap(entity.getResponseHeaders()))
                    .responseCookies(stringMap(entity.getResponseCookies()))
                    .responseBody(failure == null ? entity.getResponsePayload() : null)
                    .cookieAttributes(cookieAttributes(entity))
                    .proxyHost(entity.getProxyHost())
                    .proxySchema(entity.getProxySchema())
                    .proxyPort(entity.getProxyPort())
                    .elapsedMs(elapsedMs)
                    .startedAt(startedAt)
                    .finishedAt(finishedAt)
                    .comparisonPolicy(entity.getComparisonPolicy())
                    .build();
            ReportingBridgeRegistry.get().recordApiEvidence(evidence);
        } catch (Throwable t) {
            LOGGER.debug("Failed to emit API migration evidence (ignored, no impact on test): {}", t.toString());
        }
    }

    /** 稳定逻辑键：优先取 L2 绑定值；未接入 L2 时回退执行 ID，保持旧行为。 */
    private static String logicalCaseKey(String fallback) {
        try {
            String key = ScenarioContext.currentLogicalCaseKey();
            return key == null || key.isBlank() ? fallback : key;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    /** 用例维度：Cucumber scenario 名 → 无上下文时退化为 {@code -}。 */
    private static String caseId() {
        try {
            String scenarioId = ScenarioContext.currentScenarioId();
            return scenarioId == null || scenarioId.isBlank() ? "-" : scenarioId;
        } catch (RuntimeException ex) {
            return "-";
        }
    }

    private static int nextOccurrence(String caseId, String entityName, String method,
                                      String basePath, String endpoint) {
        OccurrenceState state = OCCURRENCES.get();
        if (!caseId.equals(state.caseId)) {
            state.caseId = caseId;
            state.counters.clear();
        }
        String key = String.join("|", nullSafe(entityName),
                method == null ? "" : method.toUpperCase(Locale.ROOT),
                nullSafe(basePath), nullSafe(endpoint));
        return state.counters.computeIfAbsent(key, k -> new AtomicInteger()).getAndIncrement();
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    /** 证据里的 baseUri 取实体自身值；为空时回落到统一解析器，保证快照能自证打到了哪个 Host。 */
    private static String resolveBaseUri(Entity entity) {
        String baseUri = entity.getBaseUri();
        return baseUri == null || baseUri.isBlank() ? ApiHostResolver.currentBaseUri() : baseUri;
    }

    /** Entity 的通用 Map → DTO 字符串 Map；null 安全。 */
    private static Map<String, String> stringMap(Map<String, ?> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : source.entrySet()) {
            out.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
        }
        return out;
    }

    private static String describeFailure(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /**
     * Cookie <b>结构位</b>：Cookie/Set-Cookie 的值在 {@code ScrubGate} 里是整值掩码，值差异不可见，
     * 故这里在脱敏之前把"属性名集合与布尔位"单独留下来，供比对时只比结构（设计 §8.3）。
     *
     * <p>键形如 {@code request.<name>} / {@code response.<name>}，值为排序后的属性名逗号串。</p>
     */
    private static Map<String, String> cookieAttributes(Entity entity) {
        Map<String, String> out = new LinkedHashMap<>();
        String cookieHeader = headerValue(entity.getRequestHeaders(), "cookie");
        if (cookieHeader != null) {
            for (String pair : cookieHeader.split(";")) {
                String name = pair.contains("=") ? pair.substring(0, pair.indexOf('=')).trim() : pair.trim();
                if (!name.isEmpty()) {
                    out.put("request." + name, "");
                }
            }
        }
        Object setCookie = headerValueObject(entity.getResponseHeaders(), "set-cookie");
        if (setCookie != null) {
            for (String line : String.valueOf(setCookie).split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split(";");
                String name = parts[0].contains("=")
                        ? parts[0].substring(0, parts[0].indexOf('=')).trim() : parts[0].trim();
                TreeSet<String> attrs = new TreeSet<>();
                for (int i = 1; i < parts.length; i++) {
                    String attr = parts[i].trim();
                    if (attr.isEmpty()) {
                        continue;
                    }
                    int eq = attr.indexOf('=');
                    attrs.add((eq > 0 ? attr.substring(0, eq) : attr).trim().toLowerCase(Locale.ROOT));
                }
                out.put("response." + name, String.join(",", attrs));
            }
        }
        return out;
    }

    private static String headerValue(Map<String, ?> headers, String lowerName) {
        Object value = headerValueObject(headers, lowerName);
        return value == null ? null : String.valueOf(value);
    }

    private static Object headerValueObject(Map<String, ?> headers, String lowerName) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, ?> entry : headers.entrySet()) {
            if (entry.getKey() != null && lowerName.equalsIgnoreCase(entry.getKey().trim())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 用例边界清掉当前线程的 occurrence 计数；由 {@link ApiEvidenceOccurrenceResolver}
     * 经 CleanState SPI 调用，新的 begin/重试因此从 0 重新编号。
     */
    public static void resetOccurrences() {
        OCCURRENCES.remove();
    }

    /** 仅供单测复位序号计数。 */
    static void resetOccurrencesForTest() {
        resetOccurrences();
    }

    /** 单线程、单 case 内的调用序号状态；caseId 变化即整体清空。 */
    private static final class OccurrenceState {
        private String caseId = "";
        private final Map<String, AtomicInteger> counters = new HashMap<>();
    }
}