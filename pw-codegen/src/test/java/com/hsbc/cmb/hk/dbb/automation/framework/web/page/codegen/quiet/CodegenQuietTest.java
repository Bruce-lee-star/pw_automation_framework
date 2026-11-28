package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.quiet;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.ShutdownCoordinator;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** codegen 启动期 NO_TIMEOUT 调用的有界执行契约。 */
public class CodegenQuietTest {

    @Test
    public void fastSetupIsExecuted() {
        AtomicBoolean ran = new AtomicBoolean(false);

        assertTrue(CodegenQuiet.bounded("test/setup-fast", () -> ran.set(true)));
        assertTrue(ran.get());
    }

    /** 挂死的 exposeBinding / addInitScript 必须放弃等待，且不污染 ShutdownCoordinator 的失败计数。 */
    @Test
    public void hungSetupIsAbandonedWithoutShutdownAccounting() {
        CountDownLatch release = new CountDownLatch(1);
        long before = ShutdownCoordinator.getFailureCount();
        try {
            assertFalse(CodegenQuiet.bounded("test/setup-hung", () -> {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertEquals("codegen 初始化不属于收尾流程，超时只 warn 不记账",
                    before, ShutdownCoordinator.getFailureCount());
        } finally {
            release.countDown();
        }
    }
}
