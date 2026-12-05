package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * 本地 JSONL 审计 sink；路径由服务端配置，不接受 MCP client 传入。
 *
 * <p>进程内持有常驻 {@link FileChannel}，避免每事件 open/append/close 的系统调用放大；
 * 文件超过 {@link #MAX_FILE_BYTES} 时轮转到 {@code .1}，读取侧仍按每帧一行解析。</p>
 */
public final class JsonlAuditSink implements AuditSink {

    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    private final Path file;
    private FileChannel channel;

    public JsonlAuditSink(Path file) {
        this.file = Objects.requireNonNull(file, "audit file").toAbsolutePath().normalize();
    }

    @Override
    public synchronized void write(ToolCallAuditEvent event) throws IOException {
        ensureOpen();
        byte[] line = (AuditJson.toLine(event) + "\n").getBytes(StandardCharsets.UTF_8);
        channel.write(ByteBuffer.wrap(line));
        if (channel.size() > MAX_FILE_BYTES) {
            rotate();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (channel != null) {
            channel.close();
            channel = null;
        }
    }

    private void ensureOpen() throws IOException {
        if (channel != null && channel.isOpen()) {
            return;
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private void rotate() throws IOException {
        channel.close();
        channel = null;
        Files.move(file, file.resolveSibling(file.getFileName() + ".1"),
                StandardCopyOption.REPLACE_EXISTING);
        ensureOpen();
    }
}
