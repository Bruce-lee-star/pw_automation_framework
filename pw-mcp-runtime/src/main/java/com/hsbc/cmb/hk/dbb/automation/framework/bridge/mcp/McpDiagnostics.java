package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;

/**
 * stderr 分级出口：stdout 只输出协议帧，诊断按 info/warn/error 三级落 stderr。
 *
 * <p>从协议层拆出的唯一原因是依赖方向：治理层（如审计轮转、写入失败）也需要同样的前缀，
 * 但不能为了一个打印方法反向依赖整个 {@link McpProtocol}。这里只承载固定文本前缀，
 * 不提供 MCP {@code logging/setLevel}，也不发 {@code notifications/message}。</p>
 */
public final class McpDiagnostics {

    private McpDiagnostics() {
    }

    public static void info(String message) {
        info(System.err, message);
    }

    public static void info(PrintStream out, String message) {
        //  诊断出口必须容忍 out 为 null：可注入入口（run/runWithMetrics/closeQuietly）
        //  都允许调用方不提供 stderr，而“没地方打日志”绝不该变成一次 NPE。
        if (out == null) {
            return;
        }
        out.println("[mcp][info] " + withoutOwnPrefix(message, "[mcp][info] "));
    }

    public static void warn(String message) {
        warn(System.err, message);
    }

    public static void warn(PrintStream out, String message) {
        if (out == null) {
            return;
        }
        out.println("[mcp][warn] " + withoutOwnPrefix(message, "[mcp][warn] "));
    }

    public static void error(String message) {
        error(System.err, message);
    }

    public static void error(PrintStream out, String message) {
        if (out == null) {
            return;
        }
        out.println("[mcp][error] " + withoutOwnPrefix(message, "[mcp][error] "));
    }

    /** 调用方偶尔会带上同级别前缀；统一在这里去掉，避免日志出现双前缀。 */
    private static String withoutOwnPrefix(String message, String prefix) {
        String text = message == null ? "" : message;
        return text.startsWith(prefix) ? text.substring(prefix.length()) : text;
    }
}
