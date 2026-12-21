package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * HAR 录制的<b>公开配置门面</b>（framework-internal，但不暴露任何 Playwright 类型）。
 *
 * <p>用途：把 {@code playwright.context.recordHar.*} 的读取、枚举归一与文件命名集中一处；
 * Playwright 驱动类型（{@code HarContentPolicy} / {@code HarMode} / {@code Path}）只在
 * {@code PlaywrightContextManager} 内部转换，业务/反射边界测试据此守住「新增公开 HAR 门面
 * 不暴露 Playwright 类型」。
 *
 * <p>安全取向：内容策略非法值一律回落 {@code OMIT}、模式非法值一律回落 {@code MINIMAL}
 * ——配置写错不能把 body / 完整网络细节带进报告产物。
 */
public final class HarRecordingConfig {

    /** 内容策略的安全回落值（不落 body）。 */
    public static final String CONTENT_OMIT = "OMIT";
    /** 录制模式的安全回落值（不采集 DNS/SSL/连接细节）。 */
    public static final String MODE_MINIMAL = "MINIMAL";

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

    /** 文件名片段长度上限（文件系统单文件名 255，留足后缀空间）。 */
    private static final int MAX_NAME_FRAGMENT = 120;

    private HarRecordingConfig() {
    }

    /** 是否启用 HAR 录制（默认 false）。 */
    public static boolean isEnabled() {
        return PlaywrightManager.config().isRecordHarEnabled();
    }

    /** 原始 HAR 目录（报告未指导落点时的兜底）。 */
    public static String directory() {
        return PlaywrightManager.config().getRecordHarDir();
    }

    /** 归一后的内容策略：只返回 OMIT / EMBED / ATTACH，非法值回落 OMIT。 */
    public static String contentPolicy() {
        String raw = PlaywrightManager.config().getRecordHarContent();
        if ("EMBED".equalsIgnoreCase(raw) || "ATTACH".equalsIgnoreCase(raw)) {
            return raw.toUpperCase(Locale.ROOT);
        }
        return CONTENT_OMIT;
    }

    /** 归一后的录制模式：只返回 MINIMAL / FULL，非法值回落 MINIMAL。 */
    public static String mode() {
        String raw = PlaywrightManager.config().getRecordHarMode();
        if ("FULL".equalsIgnoreCase(raw)) {
            return "FULL";
        }
        return MODE_MINIMAL;
    }

    /** URL 过滤（glob 或正则；空串表示全部）。 */
    public static String urlFilter() {
        return PlaywrightManager.config().getRecordHarUrlFilter();
    }

    /** HAR 目录保留天数（<=0 表示只按文件数治理）。 */
    public static int retentionDays() {
        return Math.max(0, PlaywrightManager.config().getRecordHarRetentionDays());
    }

    /** HAR 目录保留文件数上限（<=0 表示只按天数治理）。 */
    public static int retentionMaxFiles() {
        return Math.max(0, PlaywrightManager.config().getRecordHarRetentionMaxFiles());
    }

    /**
     * close 后等待 HAR 落盘的有界预算（毫秒）。使用 HAR 专属配置键，与 trace 写盘超时解耦；
     * 下限 1s，确保配置写错也不会变成无限等待。
     */
    public static long closeWaitTimeoutMs() {
        int seconds = PlaywrightManager.config().getRecordHarCloseWaitTimeoutSeconds();
        return Math.max(1000L, Math.max(1, seconds) * 1000L);
    }

    /**
     * 兜底目录中的 HAR 文件名：{@code har-<slug>-<UTC时间戳>-<outcome>.har}。
     * 报告指导落点时不用本方法（报告侧给出固定 per-case 路径）。
     */
    public static String fileName(String scenarioId, long startMs, String outcome) {
        return "har-" + slug(scenarioId) + "-" + STAMP.format(Instant.ofEpochMilli(startMs))
                + "-" + (outcome == null ? "UNKNOWN" : outcome) + ".har";
    }

    /**
     * 脱敏产物文件名：把场景窗口与结果写进名字，便于 retention 与人读核对（不写入 HAR 正文）。
     * 缺失时点用当前时间兜底，时长按 {@code 0} 处理，绝不产生负数。
     */
    public static String sanitizedFileName(String scenarioId, Long startMs, Long endMs, String outcome) {
        return sanitizedFileName(scenarioId, null, startMs, endMs, outcome);
    }

    /**
     * 脱敏产物文件名（含用例归属与短随机后缀）：同一用例两次导出、或同一秒关闭的多个 context
     * 都不会撞名覆盖。outcomeId 是可读归属，UUID 片段兜底并发/重试场景。
     */
    public static String sanitizedFileName(String scenarioId, String outcomeId,
                                           Long startMs, Long endMs, String outcome) {
        long now = FrameworkClock.currentTimeMillis();
        long start = startMs == null ? now : startMs;
        long end = endMs == null ? start : endMs;
        String owner = outcomeId == null || outcomeId.isBlank()
                ? "unknown" : trimFragment(slug(outcomeId), 32);
        return "har-" + slug(scenarioId) + "-" + owner + "-" + STAMP.format(Instant.ofEpochMilli(start))
                + "-" + Math.max(0L, end - start) + "ms-"
                + (outcome == null ? "UNKNOWN" : outcome)
                + "-" + UUID.randomUUID().toString().substring(0, 8) + ".sanitized.har";
    }

    private static String trimFragment(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 人读 slug：转小写，非 {@code [a-z0-9]} 段折叠为单个 {@code -}，去首尾并截断。 */
    public static String slug(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "unknown";
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_NAME_FRAGMENT));
        boolean pendingDash = false;
        for (int i = 0; i < lower.length() && sb.length() < MAX_NAME_FRAGMENT; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                if (pendingDash && sb.length() > 0) {
                    sb.append('-');
                }
                pendingDash = false;
                sb.append(c);
            } else {
                pendingDash = true;
            }
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }
}
