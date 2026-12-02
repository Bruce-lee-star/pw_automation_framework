package com.hsbc.cmb.hk.dbb.automation.framework.report.step;

import com.hsbc.cmb.hk.dbb.automation.framework.report.annotation.Steps;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * @Steps 注入时若构造器内部抛错（如 @RoleElement 漏传 @RoleFile），异常必须穿透到调用方，
 * 且根因链完整——不能像旧实现那样吞成 null + warn，调用方只看到后续 NPE。
 */
public class PwStepInjectorFailurePropagationTest {

    /** 模拟 Steps 类：构造器内部抛错（等价 PageObjectFactory 抛 ConfigurationException 的场景）。 */
    public static class ExplodingSteps {
        public ExplodingSteps() {
            throw new IllegalStateException("Init RoleElement field 'submit' failed: "
                    + "has NO @RoleFile. Fix options: (1) declare @RoleFile(...);");
        }
        public void step() { }
    }

    public static class Glue {
        @Steps
        public ExplodingSteps steps;
    }

    @Test
    public void constructorFailure_isPropagatedWithRootCause() {
        try {
            PwStepInjector.injectInto(new Glue());
            fail("构造器内部抛错必须穿透，不能吞成 null");
        } catch (RuntimeException e) {
            String chain = fullMessage(e);
            assertTrue(chain.contains("NO @RoleFile"), "异常链须含根因 NO @RoleFile: " + chain);
            assertTrue(chain.contains("Fix options"), "异常链须含 Fix options: " + chain);
            assertNotNull(e.getCause(), "根因须作为 cause 保留");
        }
    }

    private static String fullMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        while (t != null) {
            sb.append(t.getMessage()).append('\n');
            t = t.getCause();
        }
        return sb.toString();
    }
}
