package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Function;

/**
 * 迁移报告溯源元数据（评审 #91）：把产物与构建号 / 被测 API 版本 / 环境 / 套件绑定。
 *
 * <p>每个字段只读取标准 CI 变量（{@code BUILD_NUMBER} / {@code API_VERSION} /
 * {@code ENVIRONMENT} / {@code SUITE}），缺失时写空串而不是编造占位值——与报告其余部分
 * 「空值不显示」的口径一致，让 {@code configFingerprint} + 这些维度足以回答
 * 「这份报告是哪次构建、哪套 API 跑出来的」。</p>
 *
 * <p>解析逻辑抽成可注入两个查找函数的重载（同 {@code ReportView.ciBuild} 的做法），
 * 单测用 map 注入而不改进程级环境变量。</p>
 */
public final class MigrationMetadata {

    private final String buildNumber;
    private final String apiVersion;
    private final String environment;
    private final String suite;

    private MigrationMetadata(String buildNumber, String apiVersion, String environment, String suite) {
        this.buildNumber = buildNumber;
        this.apiVersion = apiVersion;
        this.environment = environment;
        this.suite = suite;
    }

    /** 生产入口：仅标准 CI 变量。 */
    public static MigrationMetadata collect() {
        return collect(System::getProperty, System::getenv);
    }

    /**
     * 可注入的解析入口（包级可见，供单测用 map 伪造配置层与环境变量）。
     *
     * @param config 配置读取器，按登记键取值；空白视为未命中
     * @param env    环境变量读取器，按标准 CI 变量名取值；空白视为未命中
     */
    static MigrationMetadata collect(Function<String, String> config, Function<String, String> env) {
        return new MigrationMetadata(
                resolve(null, env, null, "BUILD_NUMBER"),
                resolve(null, env, null, "API_VERSION"),
                resolve(null, env, null, "ENVIRONMENT"),
                resolve(null, env, null, "SUITE"));
    }

    private static String resolve(Function<String, String> config, Function<String, String> env,
                                  String key, String envName) {
        String fromConfig = config == null || key == null ? null : trimmed(config.apply(key));
        if (fromConfig != null) {
            return fromConfig;
        }
        String fromEnv = trimmed(env.apply(envName));
        return fromEnv == null ? "" : fromEnv;
    }

    private static String trimmed(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    /** 写入报告 JSON 的 {@code metadata} 节点（四种元数据一律写出，缺失为空串）。 */
    public void writeTo(ObjectNode report) {
        ObjectNode metadata = report.putObject("metadata");
        metadata.put("buildNumber", buildNumber);
        metadata.put("apiVersion", apiVersion);
        metadata.put("environment", environment);
        metadata.put("suite", suite);
    }

    public String buildNumber() {
        return buildNumber;
    }

    public String apiVersion() {
        return apiVersion;
    }

    public String environment() {
        return environment;
    }

    public String suite() {
        return suite;
    }
}
