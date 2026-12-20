package com.hsbc.cmb.hk.dbb.automation.framework.runner;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix.Engine;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4.TddLifecycleRule;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5.TddLifecycleExtension;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.TestNgLifecycleListener;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 适配器与兼容性矩阵的交叉校验（评审 #91）：适配器对外 ENGINE 常量必须与矩阵引擎标识一致。
 *
 * <p>矩阵在 pw-core，适配器在 pw-runner-adapter；本测试是两层之间的防漂移钉子。
 * 行为级覆盖（参数化后缀、重试信号、失败归类）由各适配器自身测试保证，此处不重复。</p>
 */
public class EngineCompatibilityMatrixTest {

    @Test
    public void adapterEngineConstantsMatchMatrix() {
        assertEquals(Engine.JUNIT4.id(), TddLifecycleRule.ENGINE);
        assertEquals(Engine.JUNIT5.id(), TddLifecycleExtension.ENGINE);
        assertEquals(Engine.TESTNG.id(), TestNgLifecycleListener.ENGINE);
    }

    @Test
    public void retrySupportMatchesImplementation() {
        assertTrue(LifecycleCompatibilityMatrix.isSupported(Engine.TESTNG,
                LifecycleCompatibilityMatrix.Scenario.RETRY));
        assertFalse(LifecycleCompatibilityMatrix.isSupported(Engine.JUNIT4,
                LifecycleCompatibilityMatrix.Scenario.RETRY));
        assertFalse(LifecycleCompatibilityMatrix.isSupported(Engine.JUNIT5,
                LifecycleCompatibilityMatrix.Scenario.RETRY));
    }
}
