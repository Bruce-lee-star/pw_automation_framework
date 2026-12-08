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
 * <p>进程内持有常驻 {@link FileChannel}，避免每事件 open/append/close 的系统调用放大。
 * 每个事件写完立即 {@code force}，断电最多丢当前这一条，不会静默丢一整段；
 * 文件超过 {@link #MAX_FILE_BYTES} 时轮转，保留 {@link #MAX_GENERATIONS} 代
 * （{@code .1} 最新，{@code .N} 最旧），读取侧仍按每帧一行解析。</p>
 */
public final class JsonlAuditSink implements AuditSink {

    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    /** 轮转保留代数：只留一代会在连续轮转时把上一条现场覆盖掉。 */
    private static final int MAX_GENERATIONS = 5;

    private final Path file;
    private final long maxFileBytes;
    private FileChannel channel;
    /** 关闭后拒绝重开：迟到 worker 的审计不该把服务收尾时关掉的文件再打开一次。 */
    private boolean closed;

    public JsonlAuditSink(Path file) {
        this(file, MAX_FILE_BYTES);
    }

    /** 包内可见：让轮转用例用极小阈值覆盖多代保留，不必真的写满 10 MB。 */
    JsonlAuditSink(Path file, long maxFileBytes) {
        this.file = Objects.requireNonNull(file, "audit file").toAbsolutePath().normalize();
        this.maxFileBytes = maxFileBytes > 0L ? maxFileBytes : MAX_FILE_BYTES;
    }

    @Override
    public synchronized void write(ToolCallAuditEvent event) throws IOException {
        ensureOpen();
        byte[] line = (AuditJson.toLine(event) + "\n").getBytes(StandardCharsets.UTF_8);
        channel.write(ByteBuffer.wrap(line));
        channel.force(false);
        if (channel.size() > maxFileBytes) {
            try {
                rotate();
            } catch (IOException e) {
                // 轮转失败不该让已发生的动作变成工具错误：继续写原文件，只把告警打到 stderr。
                System.err.println("[mcp] audit rotation failed (continuing on the same file): " + e);
                ensureOpen();
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        if (channel != null) {
            channel.close();
            channel = null;
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("audit sink is closed: " + file);
        }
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
        Path fileName = file.getFileName();
        if (fileName == null) {
            throw new IOException("audit file has no file name: " + file);
        }
        String name = fileName.toString();
        // 从最旧一代往前挪：file.(N-1) → file.N，最后 file → file.1
        for (int generation = MAX_GENERATIONS; generation > 1; generation--) {
            Path older = file.resolveSibling(name + "." + generation);
            Path newer = file.resolveSibling(name + "." + (generation - 1));
            if (Files.exists(newer)) {
                Files.move(newer, older, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Files.move(file, file.resolveSibling(name + ".1"), StandardCopyOption.REPLACE_EXISTING);
        ensureOpen();
    }
}
