package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/** 本地 JSONL 审计 sink；路径由服务端配置，不接受 MCP client 传入。 */
public final class JsonlAuditSink implements AuditSink {

    private final Path file;

    public JsonlAuditSink(Path file) {
        this.file = Objects.requireNonNull(file, "audit file");
    }

    @Override
    public synchronized void write(ToolCallAuditEvent event) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, AuditJson.toLine(event) + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }
}
