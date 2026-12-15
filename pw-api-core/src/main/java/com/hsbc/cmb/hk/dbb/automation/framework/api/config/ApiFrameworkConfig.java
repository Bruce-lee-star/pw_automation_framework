package com.hsbc.cmb.hk.dbb.automation.framework.api.config;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigKey;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.typesafe.config.Config;

/**
 * API/HTTP 侧配置管理（WEB-P1-7 收敛后更名：原名 {@code FrameworkConfig} 与
 * {@code com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfig}（现 {@code WebFrameworkConfig}）同名冲突，
 * 现统一为 {@code ApiFrameworkConfig}；Web 侧对应为 {@code WebFrameworkConfig}）。
 *
 * <p>本类专管 <b>API/HTTP</b> 侧配置（连接超时、socket 超时、SSL 校验、payload 路径等），
 * 服务 {@code framework.api.*}。所有配置项均以共享 {@link ConfigKey} 三元组
 * （key / 默认 / 描述）声明，确保与 Web 侧口径一致、可被统一审计。
 *
 * <p>解析仍走 Typesafe Config（{@link #config()}），仅当键缺失时回退 {@link ConfigKey#defaultValue()}，
 * 行为与旧实现逐字等价；词面 key 经 {@link ConfigKey} 集中登记，避免散落字符串。
 *
 * <p>⚠️ api 与 web 是两个独立模块边界，二者刻意不合并（合并会迫使一方依赖另一方）。
 * 若在同一类中同时用到两侧配置，请使用全限定名或 static import 别名以规避同名冲突。
 */
public class ApiFrameworkConfig {

    // ========================================
    // 共享 ConfigKey 元数据（key / 默认 / 描述 三元组）
    // ========================================

    /** HTTP 连接超时（毫秒）。 */
    public static final ConfigKey HTTP_CONNECTION_TIMEOUT = ConfigRegistry.API_HTTP_CONNECTION_TIMEOUT.toConfigKey();

    /** HTTP socket 超时回退值（毫秒）。 */
    public static final ConfigKey HTTP_SOCKET_TIMEOUT_FALLBACK = ConfigRegistry.API_HTTP_SOCKET_TIMEOUT_FALLBACK.toConfigKey();

    /** HTTP socket 超时（毫秒），主键。 */
    public static final ConfigKey HTTP_SOCKET_TIMEOUT = ConfigRegistry.API_HTTP_SOCKET_TIMEOUT.toConfigKey();

    /** 是否放宽 SSL 校验（默认 false，安全优先）。 */
    public static final ConfigKey HTTP_SSL_RELAX_VALIDATION = ConfigRegistry.API_HTTP_SSL_RELAX_VALIDATION.toConfigKey();

    /** 默认文件编码。 */
    public static final ConfigKey FILE_ENCODING_DEFAULT = ConfigRegistry.API_FILE_ENCODING_DEFAULT.toConfigKey();

    /** payload 文件编码。 */
    public static final ConfigKey FILE_ENCODING_PAYLOAD = ConfigRegistry.API_FILE_ENCODING_PAYLOAD.toConfigKey();

    /** JSON 解析遇未知属性是否失败。 */
    public static final ConfigKey JSON_FAIL_ON_UNKNOWN_PROPERTIES = ConfigRegistry.API_JSON_FAIL_ON_UNKNOWN_PROPERTIES.toConfigKey();

    /** JSON 单值是否接受为数组。 */
    public static final ConfigKey JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY = ConfigRegistry.API_JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY.toConfigKey();

    /** JSON 原始类型是否忽略 null。 */
    public static final ConfigKey JSON_IGNORE_NULL_FOR_PRIMITIVES = ConfigRegistry.API_JSON_IGNORE_NULL_FOR_PRIMITIVES.toConfigKey();

    /** API 默认 base URI。 */
    public static final ConfigKey API_BASE_URI_DEFAULT = ConfigRegistry.API_API_BASE_URI_DEFAULT.toConfigKey();

    /** 测试重试次数。 */
    public static final ConfigKey TEST_RETRY_COUNT = ConfigRegistry.API_TEST_RETRY_COUNT.toConfigKey();

    /** 测试重试延迟（毫秒）。 */
    public static final ConfigKey TEST_RETRY_DELAY = ConfigRegistry.API_TEST_RETRY_DELAY.toConfigKey();

    /**
     * API 请求/响应日志是否启用。
     * <p>默认 {@code false}（关闭）：SEC-1 / P-1 安全基线 —— 请求/响应体可能含凭据、token、PII，
     * 默认不应落日志以免明文泄露；确需排查时显式开启 {@code api.request.response.logging.enabled=true}
     * （开启后输出经 {@code SanitizingPrintStream} 出口强制脱敏，不绕过 {@code SensitiveDataSanitizer}）。
     */
    public static final ConfigKey API_REQUEST_RESPONSE_LOGS_ENABLED = ConfigRegistry.API_API_REQUEST_RESPONSE_LOGS_ENABLED.toConfigKey();

    /**
     *  修复 A3：原实现在【类加载时】把配置缓存成静态快照
     * （{@code private static Config config = ConfigProvider.getConfig();}）。
     * 一旦 ConfigProvider 在类初始化之后为不同 entity / 测试阶段返回新的 Config 实例，
     * 本类会一直读取那份陈旧快照，导致多实体配置被静默忽略。
     * <p>ConfigProvider 内部自身已有缓存（仅当 config 为 null/empty 时才重载），
     * 因此改为实时读取不会引入额外 IO 开销，只多一次引用读取。
     */
    private static Config config() {
        return ConfigProvider.getConfig();
    }

    // ========================================
    // HTTP Configuration
    // ========================================

    /**
     * 获取默认连接超时（毫秒）。
     * @return 连接超时（默认：30000ms）
     */
    public static int getConnectionTimeout() {
        return config().hasPath(HTTP_CONNECTION_TIMEOUT.key())
            ? config().getInt(HTTP_CONNECTION_TIMEOUT.key())
            : Integer.parseInt(HTTP_CONNECTION_TIMEOUT.defaultValue());
    }

    /**
     * 获取 socket 超时（毫秒）。
     * <p>优先读取 {@link ConfigKey} {@code http.socket.timeout}，其次 {@code http.socket.timeout.fallback}，
     * 皆无则回退默认值。
     * @return socket 超时（默认：30000ms）
     */
    public static int getSocketTimeout() {
        if (config().hasPath(HTTP_SOCKET_TIMEOUT.key())) {
            return config().getInt(HTTP_SOCKET_TIMEOUT.key());
        }
        if (config().hasPath(HTTP_SOCKET_TIMEOUT_FALLBACK.key())) {
            return config().getInt(HTTP_SOCKET_TIMEOUT_FALLBACK.key());
        }
        return Integer.parseInt(HTTP_SOCKET_TIMEOUT.defaultValue());
    }

    /**
     * 是否放宽 SSL 校验。
     * <p>注意：默认 false —— 安全优先；如需宽松校验请在配置中显式开启
     * {@code http.ssl.relax-validation=true}。键缺失时按 false 处理。
     * @return true 表示放宽校验（默认 false）
     */
    public static boolean isSslRelaxValidation() {
        return config().hasPath(HTTP_SSL_RELAX_VALIDATION.key())
            && config().getBoolean(HTTP_SSL_RELAX_VALIDATION.key());
    }

    // ========================================
    // File Encoding
    // ========================================

    /**
     * 获取默认文件编码。
     * @return 文件编码（默认：UTF-8）
     */
    public static String getFileEncoding() {
        return config().hasPath(FILE_ENCODING_DEFAULT.key())
            ? config().getString(FILE_ENCODING_DEFAULT.key())
            : FILE_ENCODING_DEFAULT.defaultValue();
    }

    /**
     * 获取 payload 文件编码。
     * @return payload 编码（默认：UTF-8）
     */
    public static String getPayloadEncoding() {
        return config().hasPath(FILE_ENCODING_PAYLOAD.key())
            ? config().getString(FILE_ENCODING_PAYLOAD.key())
            : FILE_ENCODING_PAYLOAD.defaultValue();
    }

    // ========================================
    // JSON Configuration
    // ========================================

    /**
     * JSON 解析遇未知属性是否失败。
     * @return true 表示失败（默认 false）
     */
    public static boolean shouldFailOnUnknownProperties() {
        return config().hasPath(JSON_FAIL_ON_UNKNOWN_PROPERTIES.key())
            ? config().getBoolean(JSON_FAIL_ON_UNKNOWN_PROPERTIES.key())
            : Boolean.parseBoolean(JSON_FAIL_ON_UNKNOWN_PROPERTIES.defaultValue());
    }

    /**
     * JSON 单值是否接受为数组。
     * @return true 表示接受（默认 true）
     */
    public static boolean acceptSingleValueAsArray() {
        return config().hasPath(JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY.key())
            ? config().getBoolean(JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY.key())
            : Boolean.parseBoolean(JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY.defaultValue());
    }

    /**
     * JSON 原始类型是否忽略 null。
     * @return true 表示忽略（默认 true）
     */
    public static boolean ignoreNullForPrimitives() {
        return config().hasPath(JSON_IGNORE_NULL_FOR_PRIMITIVES.key())
            ? config().getBoolean(JSON_IGNORE_NULL_FOR_PRIMITIVES.key())
            : Boolean.parseBoolean(JSON_IGNORE_NULL_FOR_PRIMITIVES.defaultValue());
    }

    // ========================================
    // API Configuration
    // ========================================

    /**
     * 获取默认 base URI。
     * @return 默认 base URI（默认：http://localhost）
     */
    public static String getDefaultBaseUri() {
        if (config().hasPath(API_BASE_URI_DEFAULT.key())) {
            return config().getString(API_BASE_URI_DEFAULT.key());
        }
        return API_BASE_URI_DEFAULT.defaultValue();
    }

    // ========================================
    // Test Configuration
    // ========================================

    /**
     * 获取测试重试次数。
     * @return 重试次数（默认：3）
     */
    public static int getRetryCount() {
        return config().hasPath(TEST_RETRY_COUNT.key())
            ? config().getInt(TEST_RETRY_COUNT.key())
            : Integer.parseInt(TEST_RETRY_COUNT.defaultValue());
    }

    /**
     * 获取测试重试延迟（毫秒）。
     * @return 重试延迟（默认：1000ms）
     */
    public static int getRetryDelay() {
        return config().hasPath(TEST_RETRY_DELAY.key())
            ? config().getInt(TEST_RETRY_DELAY.key())
            : Integer.parseInt(TEST_RETRY_DELAY.defaultValue());
    }

    // ========================================
    // API Request/Response Logging
    // ========================================

    /**
     * API 请求/响应日志是否启用。
     * @return true 表示启用（默认 false，SEC-1 安全基线）
     */
    public static boolean isApiRequestResponseLogsEnabled() {
        return config().hasPath(API_REQUEST_RESPONSE_LOGS_ENABLED.key())
            && config().getBoolean(API_REQUEST_RESPONSE_LOGS_ENABLED.key());
    }

    // ========================================
    // Utility Methods（任意 key 透传，无 ConfigKey 绑定）
    // ========================================

    /**
     * 获取原始 Config 对象供高级使用。
     * @return Config 实例
     */
    public static Config getConfig() {
        return config();
    }

    /**
     * 判断某配置路径是否存在。
     * @param path 配置路径
     * @return true 表示存在
     */
    public static boolean hasPath(String path) {
        return config().hasPath(path);
    }

    /**
     * 按路径获取字符串值。
     * @param path 配置路径
     * @return 配置值，未找到返回 null
     */
    public static String getString(String path) {
        return config().hasPath(path) ? config().getString(path) : null;
    }

    /**
     * 按路径获取整数值。
     * @param path 配置路径
     * @return 配置值，未找到返回 0
     */
    public static int getInt(String path) {
        return config().hasPath(path) ? config().getInt(path) : 0;
    }

    /**
     * 按路径获取布尔值。
     * @param path 配置路径
     * @return 配置值，未找到返回 false
     */
    public static boolean getBoolean(String path) {
        return config().hasPath(path) && config().getBoolean(path);
    }
}
