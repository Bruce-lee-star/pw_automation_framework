package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

/** 安装锁的同 JVM 语义：同进程的并发必须排队，而不是靠 30 秒超时兜底。 */
public class McpLocksContractTest {

    @Test
    public void serializesThreadsInsideOneJvm() throws Exception {
        Path lock = Files.createTempDirectory("pw-mcp-locks-").resolve("install.lock");
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<String>> results = new ArrayList<>();
        try {
            CountDownLatch start = new CountDownLatch(1);
            for (int index = 0; index < 4; index++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return McpLocks.withLock(lock, () -> {
                        maxConcurrent.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        try {
                            Thread.sleep(30L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            inside.decrementAndGet();
                        }
                        return "done";
                    });
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                //  以前同 JVM 的第二条线程会一路 tryLock 失败到 30s 再抛 IOException。
                assertEquals("done", result.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals("同 JVM 的安装临界区不得并发进入", 1, maxConcurrent.get());
    }

    @Test
    public void nestedCallOnTheSameThreadIsReentrant() throws Exception {
        Path lock = Files.createTempDirectory("pw-mcp-locks-reentrant-").resolve("install.lock");

        String result = McpLocks.withLock(lock, () -> McpLocks.withLock(lock, () -> "inner"));

        assertEquals("inner", result);
    }

    @Test
    public void lockFileAndParentDirectoryAreCreated() throws Exception {
        Path lock = Files.createTempDirectory("pw-mcp-locks-mkdir-").resolve("nested/dir/install.lock");

        assertEquals("created", McpLocks.withLock(lock, () -> "created"));
        assertEquals("锁文件本身就是互斥载体，必须留下来", true, Files.isRegularFile(lock));
    }
}