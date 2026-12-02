package com.hsbc.cmb.hk.dbb.automation.framework.report;

import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.FrameworkSourceScan;
import org.junit.jupiter.api.Test;

/**
 * 框架形态守卫（pw-reports）：线程优先级只能由 {@code FrameworkThreads} 决定，
 * 当前时间只能由 {@code FrameworkClock} 读取。
 *
 * <p>报告侧虽然不承载截止时间，但步骤/场景时长直接进产物：一旦有人绕过时间源，
 * 虚拟时钟下的时长与黄金输出又会变得不可控。</p>
 */
class FrameworkSourceShapeTest {

    /** 必有的源文件：证明扫描根指向本模块，避免守卫静默通过。 */
    private static final String SCAN_SENTINEL = "RecordingSession.java";

    @Test
    void priorityIsOnlyDecidedByPolicyClass() {
        FrameworkSourceScan.assertPriorityOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }

    @Test
    void timeIsOnlyReadThroughPolicyClass() {
        FrameworkSourceScan.assertTimeOnlyByPolicyClass(
                FrameworkSourceScan.moduleSourceRoot(), SCAN_SENTINEL);
    }
}
