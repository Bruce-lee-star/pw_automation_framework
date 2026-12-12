package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.PrintStream;
import java.util.Objects;

/** 未配置文件审计时的默认 sink：只写 stderr，不污染协议 stdout。 */
public final class StderrAuditSink implements AuditSink {

    private final PrintStream diagnostics;

    public StderrAuditSink(PrintStream diagnostics) {
        this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics");
    }

    @Override
    public synchronized void write(ToolCallAuditEvent event) {
        diagnostics.println("[mcp-audit] " + AuditJson.toLine(event));
    }
}
