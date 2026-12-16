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

    /** 轮询退让：被打断就恢复中断位，让外层按超时/中断自行收口。 */
    private static void pausePoll() {
        try {
            Thread.sleep(LOCK_POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final ThreadLocal<Map<Path, Integer>> DEPTH =
            ThreadLocal.withInitial(HashMap::new);

    /**
     * 同一 JVM 内按目标文件串行化的守卫。
     *
     * <p>OS 文件锁对同进程是"重入"语义：第二条线程拿同一个文件会直接抛
     * {@link OverlappingFileLockException}，它既不能排队也不能表达"前面有人"。所以进程内先过一道
     * {@link java.util.concurrent.locks.ReentrantLock}，让同 JVM 的并发变成正常排队；跨进程互斥仍交给
     * 文件锁。表项按锁文件路径累积（安装目标数量有限），不做淘汰。</p>
     */
    private static final java.util.concurrent.ConcurrentMap<Path,
            java.util.concurrent.locks.ReentrantLock> JVM_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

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
        //  进程内先排队：同 JVM 的第二个调用方等前一个走完，而不是在 tryLock 上转 30s 再报超时。
        java.util.concurrent.locks.ReentrantLock guard =
                JVM_LOCKS.computeIfAbsent(target, key -> new java.util.concurrent.locks.ReentrantLock());
        boolean guardHeld;
        try {
            guardHeld = guard.tryLock(LOCK_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for " + target, e);
        }
        if (!guardHeld) {
            throw new IOException("timed out after " + LOCK_TIMEOUT_MILLIS + " ms waiting for " + target
                    + " inside this JVM; another pw thread may be stuck");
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
        } finally {
            guard.unlock();
        }
    }

    /**
     * 有界等锁。
     *
     * <p>原来直接用阻塞的 {@code channel.lock()}：另一个进程持锁挂死时调用方会永久挂着，
     * 而且同一 JVM 里跨线程重复加锁会抛 {@link OverlappingFileLockException}（一个没人能处理的
     * 运行时异常）。现在同 JVM 的并发已由 {@link #JVM_LOCKS} 排队，这里的轮询只兜底跨进程竞争
     * （以及同类异常），超时后给出可诊断的 IOException。</p>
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
                //  本 JVM 的另一条线程已持有：退让一个轮询间隔再试。
                //  这里原来是空转，30s 超时窗口内会把一个核烧满，还会把"等待"写成"忙等"。
                pausePoll();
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
