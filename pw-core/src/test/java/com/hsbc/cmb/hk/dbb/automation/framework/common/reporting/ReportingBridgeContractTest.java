package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

/**
 * {@link ReportingBridge} 的 HAR 契约：默认实现必须 no-op（非报告环境零副作用）。
 */
public class ReportingBridgeContractTest {

    private final ReportingBridge noop = new ReportingBridge() {
    };

    @Test
    public void harTargetDefaultsToNull() {
        assertNull("未接报告时不得指导落点", noop.harTarget());
        assertNull("按 outcomeId 解析也不得指导落点", noop.harTargetByOutcomeId("case-1"));
    }

    @Test
    public void attachHarDefaultsToNoOp() {
        Path har = Paths.get("does-not-exist.har");
        // 不抛异常、不写文件、不解析用例归属
        noop.attachHar(har);
        assertFalse("未接报告时挂载必须返回 false", noop.attachHar("case-1", har));
        assertFalse(noop.attachHar(null, har));
        assertFalse(noop.attachHar("", har));
    }
}
