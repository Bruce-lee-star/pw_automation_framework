package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/** 用户级安装状态的文件锁；install/use/IDE 合并共用，避免并行写撕裂。 */
final class McpLocks {

    /** 等锁上限：与审计写入锁同一量级；超过它说明另一个进程卡住了，报错比无限挂起有用。 */
    static final long LOCK_TIMEOUT_MILLIS = 30_000L;
    /** 轮询间隔：25ms 足够让等待方感知释放，又不至于把 CPU 烧在自旋上。 */
    private static final long LOCK_POLL_MILLIS = 25L;

    private static final ThreadLocal<Map<Path, Integer>> DEPTH =
            ThreadLocal.withInitial(HashMap::new);

    @FunctionalInterface
    interface Action<T> {
        T run() throws IOException;
    }

    private McpLocks() {
    }

    /** 同一 JVM 内的嵌套调用按可重入处理；跨进程仍由 OS 文件锁互斥。 */
    static <T> T withLock(Path lockFile, Action<T> action) throws IOException {
        Path target = lockFile.toAbsolutePath().normalize();
        Map<Path, Integer> depths = DEPTH.get();
        int depth = depths.getOrDefault(target, 0);
        if (depth > 0) {
            depths.put(target, depth + 1);
            try {
                return action.run();
            } finally {
                depths.put(target, depth);
            }
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            FileLock lock = acquire(channel, target);
            try {
                depths.put(target, 1);
                try {
                    return action.run();
                } finally {
                    depths.put(target, 0);
                    if (depths.values().stream().allMatch(value -> value == 0)) {
                        DEPTH.remove();
                    }
                }
            } finally {
                lock.release();
            }
        }
    }

    /**
     * 有界等锁。
     *
     * <p>原来直接用阻塞的 {@code channel.lock()}：另一个进程持锁挂死时调用方会永久挂着，
     * 而且同一 JVM 里跨线程重复加锁会抛 {@link OverlappingFileLockException}（一个没人能处理的
     * 运行时异常）。改成轮询 {@code tryLock}：同 JVM 的第二次加锁与跨进程竞争走同一条"等待"路径，
     * 超时后给出可诊断的 IOException。</p>
     */
    private static FileLock acquire(FileChannel channel, Path target) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(LOCK_TIMEOUT_MILLIS);
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (OverlappingFileLockException e) {
                //  本 JVM 的另一条线程已持有：继续等，别把并发写成崩溃。
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("timed out after " + LOCK_TIMEOUT_MILLIS
                        + " ms waiting for " + target + "; another pw process may be stuck");
            }
            try {
                Thread.sleep(LOCK_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for " + target, e);
            }
        }
    }
}
