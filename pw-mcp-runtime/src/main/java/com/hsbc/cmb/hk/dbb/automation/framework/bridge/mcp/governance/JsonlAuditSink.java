package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpDiagnostics;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 本地 JSONL 审计 sink；路径由服务端配置，不接受 MCP client 传入。
 *
 * <p>进程内持有常驻 {@link FileChannel}，避免每事件 open/append/close 的系统调用放大。
 * 写入按阶段分级：执行前 intent 只追加、不逐条 {@code force}；result/中断类事件仍逐条
 * {@code force(false)}（它们本来就走异步写线程）。锚点按「每 {@link #ANCHOR_BATCH_EVENTS} 条
 * 或每 {@link #ANCHOR_INTERVAL_NANOS} 纳秒」推进一次，轮转与关闭时强制推进；锚点落盘前会
 * 补齐一次 force，因此不会把未落盘的链位置写进锚点。文件超过 {@link #MAX_FILE_BYTES} 时轮转，
 * 保留 {@link #MAX_GENERATIONS} 代（{@code .1} 最新，{@code .N} 最旧），读取侧仍按每帧一行解析。</p>
 *
 * <p>同一审计文件在 JVM 内按规范化路径串行化，跨进程再用 {@code .lock} 旁车文件互斥。
 * 锁内刷新链尾再追加，避免两个进程各自缓存旧 {@code chainPrev} 写出分叉链。</p>
 */
public final class JsonlAuditSink implements AuditSink {

    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    private static final long LOCK_TIMEOUT_SECONDS = 30L;
    /** 锚点推进阈值：单条事件不为外部锚点付一次 temp-file + atomic-move 的磁盘代价。 */
    private static final int ANCHOR_BATCH_EVENTS = 32;
    private static final long ANCHOR_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final Map<Path, ReentrantLock> FILE_LOCKS = new ConcurrentHashMap<>();
    /** 轮转保留代数：只留一代会在连续轮转时把上一条现场覆盖掉；读侧按同一代数顺序校验链。 */
    static final int MAX_GENERATIONS = 5;

    private final Path file;
    private final long maxFileBytes;
    private final ReentrantLock writeLock;
    private FileChannel channel;
    /** 链密钥只在首次写入时生成；与审计文件同目录，读侧据此验签。 */
    private String chainKey;
    private long chainSeq;
    private String chainPrev = AuditChain.GENESIS;
    /** 链的起点证据：锚点记录它，读侧据此发现“删掉链首若干条”。 */
    private long chainStartSeq;
    private String chainStartHash = "";
    private long observedSize = -1L;
    private Object observedFileKey;
    /**
     * 关闭后拒绝重开：迟到 worker 的审计不该把服务收尾时关掉的文件再打开一次。
     *
     * <p>volatile 且不再由 {@code synchronized} 保护：`write`/`close` 若仍是实例同步方法，
     * 一个线程在等跨进程文件锁时会攥着实例监视器，把本实例所有写入一起堵住，
     * 锁序调整就白做了。通道与链状态仍由 {@code writeLock} 独占。</p>
     */
    private volatile boolean closed;
    /** 自上次推进锚点以来写入的事件数；只用于节流，不参与链校验。 */
    private int pendingAnchorEvents;
    private long lastAnchorNanos = System.nanoTime();
    /** 审计目录已确认存在；进程内只建一次，删除后由 re-open 路径补建。写线程与重开路径共享此结论，故 volatile。 */
    private volatile boolean parentReady;
    public JsonlAuditSink(Path file) {
        this(file, MAX_FILE_BYTES);
    }

    /** 包内可见：让轮转用例用极小阈值覆盖多代保留，不必真的写满 10 MB。 */
    JsonlAuditSink(Path file, long maxFileBytes) {
        this.file = Objects.requireNonNull(file, "audit file").toAbsolutePath().normalize();
        this.maxFileBytes = maxFileBytes > 0L ? maxFileBytes : MAX_FILE_BYTES;
        this.writeLock = FILE_LOCKS.computeIfAbsent(this.file, ignored -> new ReentrantLock());
    }

    @Override
    public void write(ToolCallAuditEvent event) throws IOException {
        try {
            writeOnce(event);
        } catch (ClosedByInterruptException e) {
            //  FileChannel 是可中断通道：线程在写盘途中被 interrupt 时 JVM 会关闭通道并抛这个异常。
            //  它是唯一能原地恢复的写失败——清掉中断位、重开通道，把这条事件重写一次；
            //  其它 IOException（残行、锚点篡改、锁超时）仍按 fail-closed 抛回调用方。
            if (!reopenAfterInterrupt(e)) {
                throw e;
            }
            writeOnce(event);
        }
    }

    /**
     * 中断恢复：清中断位后重开通道。
     *
     * <p>不清中断位就重开是没用的——随后的残行探针要读文件尾，任何阻塞 I/O 都会立刻再失败。</p>
     *
     * @return true=通道已重新打开，可以重试一次；false=恢复失败，原异常应按 fail-closed 抛回
     */
    private boolean reopenAfterInterrupt(ClosedByInterruptException cause) {
        Thread.interrupted();
        writeLock.lock();
        try {
            closeChannel();
            ensureOpenLocked();
            McpDiagnostics.warn("audit channel was closed by an interrupt; reopened and retried once: " + file);
            return true;
        } catch (IOException | RuntimeException e) {
            cause.addSuppressed(e);
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    private void writeOnce(ToolCallAuditEvent event) throws IOException {
        //  锁序：先跨进程文件锁，再 JVM 内 writeLock。
        //  反过来（先内存锁再睡等文件锁）会让一个外部进程把本 JVM 的所有审计写入——包括
        //  执行前的 intent 同步路径——一起堵在内存锁上，最长 30s。交换之后，等锁的线程不持有
        //  任何本地锁，本地其它写者仍能推进自己的事件。
        Path lockFile = lockFile();
        ensureParentReady(lockFile);
        try (FileChannel lockChannel = openLockChannel(lockFile);
             FileLock ignored = exclusiveLock(lockChannel)) {
            writeLock.lock();
            try {
                ensureOpenLocked();
                //  锚点被篡改或换了密钥时必须当场拒绝写入，不能等按批推进才暴露。
                AuditChain.assertAnchorConsistent(file, chainKey);
                String chained = AuditChain.decorate(
                        AuditJson.toLine(event), chainKey, chainSeq, chainPrev);
                ensureChainStartLocked(chained);
                byte[] line = (chained + "\n").getBytes(StandardCharsets.UTF_8);
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) {
                    //  FileChannel.write 不保证一次写满；短写会让审计行截断且链无法校验。
                    channel.write(buffer);
                }
                //  intent 在工具执行前同步写：只追加到 page cache，不为它付 force 的固定延迟。
                //  result/中断事件本来就由异步写线程落盘，保留逐条 force 的持久化强度。
                boolean intent = "intent".equals(event.metadata().get(AuditJson.AUDIT_PHASE));
                boolean forced = false;
                if (!intent) {
                    channel.force(false);
                    forced = true;
                }
                chainPrev = AuditChain.hashOf(chained);
                chainSeq++;
                rememberObservedState();
                pendingAnchorEvents++;
                if (channel.size() > maxFileBytes) {
                    //  轮转前先把锚点推到当前链尾：旧一代被改名后，锚点仍指向这份审计文件。
                    flushLocked();
                    try {
                        rotateLocked();
                    } catch (IOException e) {
                        // 轮转失败不该让已发生的动作变成工具错误：继续写原文件，只把告警打到 stderr。
                        McpDiagnostics.warn("audit rotation failed (continuing on the same file): " + e);
                        ensureOpenLocked();
                    }
                } else if (pendingAnchorEvents >= ANCHOR_BATCH_EVENTS
                        || System.nanoTime() - lastAnchorNanos >= ANCHOR_INTERVAL_NANOS) {
                    if (!forced) {
                        channel.force(false);
                    }
                    advanceAnchorLocked();
                    pendingAnchorEvents = 0;
                    lastAnchorNanos = System.nanoTime();
                }
            } finally {
                writeLock.unlock();
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        IOException failure = null;
        //  与 writeOnce 同一锁序：先文件锁、再 writeLock。关闭路径也不能在等文件锁时持有内存锁，
        //  否则一个正在写审计的外部进程会让"关桥"卡满 30s。
        if (channel != null && channel.isOpen()) {
            //  关闭前把最后一批 intent 的 force 与锚点补齐，不能因为节流而丢掉收尾证据。
            try (FileChannel lockChannel = openLockChannel(lockFile());
                 FileLock ignored = exclusiveLock(lockChannel)) {
                writeLock.lock();
                try {
                    flushLocked();
                } finally {
                    writeLock.unlock();
                }
            } catch (IOException e) {
                failure = e;
            }
        }
        writeLock.lock();
        try {
            //  closeChannel 的 RuntimeException 也不能把 writeLock 留在锁住状态。
            try {
                closeChannel();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        } finally {
            writeLock.unlock();
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** 在持有文件锁的前提下把当前链位置落盘并推进锚点。 */
    private void flushLocked() throws IOException {
        if (channel == null || !channel.isOpen()) {
            return;
        }
        channel.force(false);
        advanceAnchorLocked();
        pendingAnchorEvents = 0;
        lastAnchorNanos = System.nanoTime();
    }

    /**
     * 只把锚点推进到本 sink 已写出的最后一条；多 sink 交错时若别的 writer 已经推进得更远，
     * 这里跳过而不是把锚点往回拉，避免正常关闭被 "anchor is ahead" 误判成篡改。
     */
    private void advanceAnchorLocked() throws IOException {
        if (chainKey == null || chainSeq <= 0L) {
            return;
        }
        long targetSeq = chainSeq - 1L;
        AuditChain.Anchor existing = AuditChain.readAnchor(file);
        if (existing != null && existing.valid()
                && AuditChain.keyId(chainKey).equals(existing.keyId())
                && (existing.seq() > targetSeq
                    || (existing.seq() == targetSeq && existing.hash().equals(chainPrev)))) {
            return;
        }
        //  损坏、换密钥或同 seq 不同 hash 都交给 updateAnchor 按统一 fail-closed 口径抛错。
        AuditChain.updateAnchor(file, chainKey, targetSeq, chainPrev,
                chainStartSeq, chainStartHash);
    }

    /** 在首条事件落盘前固定链起点；已有带起点锚点时优先复用，避免删除后再启动被重新自举。 */
    private void ensureChainStartLocked(String chained) throws IOException {
        if (chainStartSeq > 0L) {
            return;
        }
        AuditChain.Anchor anchor = AuditChain.readAnchor(file);
        if (anchor != null && anchor.hasStart()) {
            chainStartSeq = anchor.startSeq();
            chainStartHash = anchor.startHash();
            return;
        }
        AuditChain.Tail first = AuditChain.firstAcrossRotations(file);
        if (first.chained()) {
            chainStartSeq = first.seq();
            chainStartHash = first.hash();
            return;
        }
        chainStartSeq = 1L;
        chainStartHash = AuditChain.hashOf(chained);
    }

    private Path lockFile() {
        Path fileName = file.getFileName();
        if (fileName == null) {
            throw new IllegalStateException("audit file has no file name: " + file);
        }
        return file.resolveSibling(fileName + ".lock");
    }

    private FileLock exclusiveLock(FileChannel lockChannel) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCK_TIMEOUT_SECONDS);
        while (true) {
            try {
                FileLock lock = lockChannel.tryLock();
                if (lock != null) {
                    return lock;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new IOException("timed out waiting for audit file lock: " + file);
                }
                long sleepMillis = Math.max(1L,
                        Math.min(50L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                try {
                    TimeUnit.MILLISECONDS.sleep(sleepMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting for audit file lock: " + file, e);
                }
            } catch (OverlappingFileLockException e) {
                //  同 JVM 内另一个写者正持有该锁：这是"暂时占用"，不是永久故障。
                //  直接转成 IOException 会让并发写审计的第二个线程永久丢掉这条事件。
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new IOException("timed out waiting for audit file lock"
                            + " (held by another writer in this JVM): " + file, e);
                }
                long sleepMillis = Math.max(1L,
                        Math.min(50L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                try {
                    TimeUnit.MILLISECONDS.sleep(sleepMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting for audit file lock: " + file, interrupted);
                }
            }
        }
    }

    private void ensureOpenLocked() throws IOException {
        if (closed) {
            throw new IOException("audit sink is closed: " + file);
        }
        ensureParentReady(file);
        Observed observed = observe();
        if (channel != null && channel.isOpen()) {
            if (observed.size() == observedSize
                    && Objects.equals(observed.fileKey(), observedFileKey)) {
                //  快路径：文件没被别人动过，最后一行就是我们自己刚写完的完整行。
                //  残行探针要回读文件尾，却挂在每次工具调用的同步段上——只该在"文件确实变了"时付这笔钱。
                return;
            }
            // 别的进程追加或轮转过；旧 channel 可能已指向被改名后的文件，必须重开再续链。
            channel.close();
            channel = null;
        }
        //  只有真正要重开时才做残行探针：外部截断/半行追加会破坏链，必须当场拒绝继续写。
        requireCompleteLastLine();
        channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        if (chainKey == null) {
            try {
                chainKey = AuditChain.key(file, true);
            } catch (IOException | RuntimeException e) {
                // 链初始化失败时不能留下一个半开的审计文件；写侧随后按 fail-closed 抛错。
                closeChannel();
                throw e;
            }
        }
        // 重开、轮转或检测到外部写入后接着最后一条链记录继续，不能从 1 重新开始。
        AuditChain.Tail tail = AuditChain.tailAcrossRotations(file);
        chainSeq = tail.seq() + 1L;
        chainPrev = tail.hash();
        rememberObservedState();
    }

    /**
     * 审计目录只建一次：每个事件都调 {@code createDirectories} 是纯浪费（实测两次约占单事件
     * 固定开销的四分之一），而这条路径在每个工具调用的同步段上。
     */
    private void ensureParentReady(Path target) throws IOException {
        if (parentReady) {
            return;
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        parentReady = true;
    }

    /** 目录被外部删掉时补建一次再重开：审计不该因为"目录不在了"整条链路失败。 */
    private FileChannel openLockChannel(Path lockFile) throws IOException {
        try {
            return FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (NoSuchFileException e) {
            parentReady = false;
            ensureParentReady(lockFile);
            return FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        }
    }

    /** 残行是写中断的证据；APPEND 直接续写会把两条记录粘成一行，必须 fail-closed。 */
    private void requireCompleteLastLine() throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        long size = Files.size(file);
        if (size == 0L) {
            return;
        }
        try (FileChannel probe = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer last = ByteBuffer.allocate(1);
            int read = probe.read(last, size - 1L);
            if (read != 1 || last.get(0) != (byte) '\n') {
                throw new IOException("audit file has an unterminated trailing line; refusing to append: "
                        + file);
            }
        }
    }

    private Observed observe() throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new Observed(attributes.size(), attributes.fileKey());
        } catch (NoSuchFileException e) {
            return new Observed(0L, null);
        }
    }

    private void rememberObservedState() throws IOException {
        Observed observed = observe();
        observedSize = observed.size();
        observedFileKey = observed.fileKey();
    }

    private void closeChannel() throws IOException {
        if (channel != null) {
            channel.close();
            channel = null;
        }
    }

    private record Observed(long size, Object fileKey) {
    }

    private void rotateLocked() throws IOException {
        closeChannel();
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
        ensureOpenLocked();
    }
}
