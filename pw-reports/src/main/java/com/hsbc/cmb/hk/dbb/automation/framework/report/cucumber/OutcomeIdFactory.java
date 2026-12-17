package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdGenerator;

import java.time.ZonedDateTime;

/**
 * outcomeId 构造——{@code yyyyMMdd-HHmmss-<SHA-256 hex>}。
 *
 * <p>身份生成权威已下沉到 L2 {@link CaseIdGenerator}；本类保留为报告侧兼容外观，
 * 使既有调用方与测试零改动，且不再出现第二份摘要算法。</p>
 *
 * <p>唯一性：冲突（scenario outline 同名示例、重试插件重发 TestCaseStarted）由
 * {@code ReportBus.startCase} 追加 {@code -2/-3} 后缀解决；本类只负责 base id。</p>
 */
public final class OutcomeIdFactory {

    private OutcomeIdFactory() {
    }

    /** @param featureUri feature 文件 URI（{@code file:///.../login.feature} 或相对路径均可） */
    public static String baseId(String featureUri, int line, String scenarioName) {
        return CaseIdGenerator.bdd(featureUri, line, scenarioName);
    }

    static String baseId(String featureUri, int line, String scenarioName, ZonedDateTime timestamp) {
        return CaseIdGenerator.bdd(featureUri, line, scenarioName, timestamp);
    }

    /** Prefix the SHA-256 hex digest of a case identity with the local time to seconds. */
    public static String timestampedId(String rawId) {
        return CaseIdGenerator.timestampedId(rawId);
    }

    static String timestampedId(String rawId, ZonedDateTime timestamp) {
        return CaseIdGenerator.timestampedId(rawId, timestamp);
    }

    /** feature 文件名去目录与扩展名（{@code login.feature} → {@code login}）。 */
    public static String featureBaseName(String featureUri) {
        return CaseIdGenerator.featureBaseName(featureUri);
    }

    /**
     * feature 文件名（basename，<b>保留</b>扩展名）用作展示名——与
     * {@link #featureBaseName(String)} 的稳定身份口径刻意分开：前者给报告读者看
     * （{@code login.feature}），后者参与 outcomeId / rerun 身份与 slug（{@code login}）。
     *
     * <p>兼容正斜杠与反斜杠分隔、{@code file:} / {@code classpath:} 等 scheme
     * 及 Windows 盘符；null/blank 或只有目录时回退 {@code feature}。</p>
     */
    public static String featureFileName(String featureUri) {
        if (featureUri == null || featureUri.isBlank()) {
            return "feature";
        }
        String s = featureUri.strip().replace('\\', '/');
        int scheme = s.indexOf(':');
        if (scheme >= 0) {
            s = s.substring(scheme + 1);
        }
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        return s.isEmpty() ? "feature" : s;
    }

    /** slug 化：小写 + 折叠 + 限长。 */
    public static String slug(String raw) {
        return CaseIdGenerator.slug(raw);
    }
}
