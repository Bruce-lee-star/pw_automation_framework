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
        out.println("[mcp][info] " + message);
    }

    public static void warn(String message) {
        warn(System.err, message);
    }

    public static void warn(PrintStream out, String message) {
        out.println("[mcp][warn] " + message);
    }

    public static void error(String message) {
        error(System.err, message);
    }

    public static void error(PrintStream out, String message) {
        out.println("[mcp][error] " + message);
    }
}
