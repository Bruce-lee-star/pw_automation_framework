package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.FrameworkSourceScan;
import org.junit.Test;

/**
 * 框架形态守卫（pw-codegen）：线程优先级只能由 {@code FrameworkThreads} 决定，
 * 当前时间只能由 {@code FrameworkClock} 读取。
 */
public class FrameworkSourceShapeTest {

    /** 必有的源文件：证明扫描根指向本模块，避免守卫静默通过。 */
    private static final String SCAN_SENTINEL = "CodegenLauncher.java";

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
