package com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate;

import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.SoftAssertions;

/**
 * 软断言状态的用例边界复位器（core 内置，经 SPI 自动发现）。
 *
 * <p>纯 API / TDD 路径不经过 Web 监听器，软断言必须在这里统一收口。
 * 未上报的失败视为残留（WARN，严格模式可升级为失败），复位仍无条件执行。
 */
public final class SoftAssertionsResolver implements StateResolver {

    @Override
    public String name() {
        return "framework.softAssertions";
    }

    @Override
    public void reset() {
        SoftAssertions.clearForCurrentThread();
    }

    @Override
    public boolean isDirty() {
        return SoftAssertions.hasFailures();
    }
}
