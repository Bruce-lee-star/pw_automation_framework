package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * API 迁移比对的配置访问器（{@code pw-core} 侧，供 {@code pw-api-core} 与 {@code pw-reports} 共同读取）。
 *
 * <p><b>为什么放在 core 而不是 api 模块</b>：比对器（{@code pw-reports}）必须读同一套开关，
 * 而 {@code pw-reports} 不允许依赖 {@code pw-api-core}（不变量 I7）。键登记在
 * {@link ConfigRegistry}，访问器自然跟着登记表走。</p>
 *
 * <p><b>为什么必须走 {@link ConfigReader}</b>：{@code ApiFrameworkConfig} 读的是
 * {@code ConfigFactory.parseFile(...).resolve()} 快照，<b>不合并 JVM 系统属性</b>。用它读迁移开关会让
 * {@code -Dapi.migration.enabled=true} 静默失效——两轮都不采集、比对器拿到空快照、流水线照样是绿的。
 * 这是必须堵死的假绿，故迁移键一律经 {@code ConfigReader}（系统属性 → 环境变量 → 配置文件 → 默认值）。</p>
 */
public final class MigrationConfig {

    /** 比对模式：只出报告 / 有 ERROR 时非零退出。 */
    public enum Mode { COMPARE, ENFORCE }

    /** 轮次角色：仅用于目录命名与报告标注。 */
    public enum Role { AUTO, BASELINE, CANDIDATE }

    /** 正文落盘方式。 */
    public enum BodyMode { SIDECAR, INLINE }

    /** Cookie 比较策略。 */
    public enum CookieCompare { STRUCTURE, NONE }

    /** 稳定键模式。 */
    public enum KeyMode { CASE_STEP, API_ONLY }

    private MigrationConfig() {
    }

    /** 总开关；关闭时采集路径零开销。 */
    public static boolean enabled() {
        return readBoolean(ConfigRegistry.API_MIGRATION_ENABLED);
    }

    public static Mode mode() {
        return readEnum(ConfigRegistry.API_MIGRATION_MODE, Mode.class, Mode.COMPARE);
    }

    /** 轮次标识；空 = 由 sink 按 JVM 启动时刻生成。 */
    public static String runId() {
        return readString(ConfigRegistry.API_MIGRATION_RUN_ID, "");
    }

    public static Role role() {
        return readEnum(ConfigRegistry.API_MIGRATION_ROLE, Role.class, Role.AUTO);
    }

    public static boolean arrayOrderSensitive() {
        return readBoolean(ConfigRegistry.API_MIGRATION_ARRAY_ORDER_SENSITIVE);
    }

    public static BodyMode bodyMode() {
        return readEnum(ConfigRegistry.API_MIGRATION_BODY_MODE, BodyMode.class, BodyMode.SIDECAR);
    }

    public static int bodyMaxBytes() {
        return readInt(ConfigRegistry.API_MIGRATION_BODY_MAX_BYTES, 0);
    }

    public static int previewBytes() {
        return readInt(ConfigRegistry.API_MIGRATION_PREVIEW_BYTES, 256);
    }

    public static int flushRecords() {
        int value = readInt(ConfigRegistry.API_MIGRATION_FLUSH_RECORDS, 200);
        return value <= 0 ? 200 : value;
    }

    /** 易变响应头追加项（逗号分隔）；空元素被丢弃。 */
    public static List<String> volatileFields() {
        return readList(ConfigRegistry.API_MIGRATION_VOLATILE_FIELDS);
    }

    /** 易变正文 JSON path 追加项（逗号分隔）。 */
    public static List<String> volatileJsonPaths() {
        return readList(ConfigRegistry.API_MIGRATION_VOLATILE_JSON_PATHS);
    }

    public static CookieCompare cookieCompare() {
        return readEnum(ConfigRegistry.API_MIGRATION_COOKIE_COMPARE, CookieCompare.class, CookieCompare.STRUCTURE);
    }

    public static boolean failureOnMissing() {
        return readBoolean(ConfigRegistry.API_MIGRATION_FAILURE_ON_MISSING);
    }

    public static KeyMode keyMode() {
        return readEnum(ConfigRegistry.API_MIGRATION_KEY_MODE, KeyMode.class, KeyMode.CASE_STEP);
    }

    public static int compareNodeBudget() {
        int value = readInt(ConfigRegistry.API_MIGRATION_COMPARE_NODE_BUDGET, 200_000);
        return value <= 0 ? 200_000 : value;
    }

    /** 取键的生效值，缺省回落到注册表默认值。 */
    public static String readString(ConfigRegistry key, String fallback) {
        String value = ConfigReader.resolve(key.key(), key.defaultValue());
        return value == null || value.isEmpty() ? fallback : value.trim();
    }

    /** 布尔解析与 {@link ConfigRegistry#booleanValue()} 同口径：true/yes/1 视为开启，其余 fail-closed。 */
    public static boolean readBoolean(ConfigRegistry key) {
        String value = ConfigReader.resolve(key.key(), key.defaultValue());
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return "true".equalsIgnoreCase(trimmed) || "yes".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
    }

    public static int readInt(ConfigRegistry key, int fallback) {
        String value = ConfigReader.resolve(key.key(), key.defaultValue());
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public static List<String> readList(ConfigRegistry key) {
        String value = ConfigReader.resolve(key.key(), key.defaultValue());
        if (value == null || value.trim().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static <E extends Enum<E>> E readEnum(ConfigRegistry key, Class<E> type, E fallback) {
        String value = ConfigReader.resolve(key.key(), key.defaultValue());
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}