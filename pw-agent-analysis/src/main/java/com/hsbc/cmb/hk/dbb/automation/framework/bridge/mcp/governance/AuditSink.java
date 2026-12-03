package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;

/** 治理审计 sink；实现绝不能写协议 stdout。 */
public interface AuditSink extends AutoCloseable {

    void write(ToolCallAuditEvent event) throws IOException;

    @Override
    default void close() throws IOException {
        // no-op by default
    }
}
