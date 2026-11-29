package com.hsbc.cmb.hk.dbb.automation.framework.api;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.FrameworkSourceScan;
import org.junit.Test;

/**
 * 框架形态守卫（pw-api-core）：线程优先级只能由 {@code FrameworkThreads} 决定，
 * 当前时间只能由 {@code FrameworkClock} 读取。
 *
 * <p>API 侧用时间算请求耗时与安全审计时间戳：绕开时间源会让耗时在虚拟时钟下失真。</p>
 */
public class FrameworkSourceShapeTest {

    /** 必有的源文件：证明扫描根指向本模块，避免守卫静默通过。 */
    private static final String SCAN_SENTINEL = "SecurityAudit.java";

    @Test
    public void priorityIsOnlyDecidedByPolicyClass() {
        FrameworkSourceScan.assertPriorityOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }

    @Test
    public void timeIsOnlyReadThroughPolicyClass() {
        FrameworkSourceScan.assertTimeOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }
}
