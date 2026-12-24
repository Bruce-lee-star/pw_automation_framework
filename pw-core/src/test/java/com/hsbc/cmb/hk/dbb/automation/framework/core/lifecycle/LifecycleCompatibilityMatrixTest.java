package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix.Cell;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix.Engine;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix.Scenario;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleCompatibilityMatrix.Support;
import org.junit.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 兼容性矩阵契约（评审 #91）：矩阵必须全填满、无重复、级别与实现事实一致。
 *
 * <p>矩阵是文档与测试共享的唯一事实来源；本测试防止「新增引擎/场景后漏声明单元格」，
 * 以及防止把不支持的能力写成 SUPPORTED 造成假绿。</p>
 */
public class LifecycleCompatibilityMatrixTest {

    @Test
    public void matrixIsComplete() {
        List<Cell> cells = LifecycleCompatibilityMatrix.cells();

        assertEquals(Engine.values().length * Scenario.values().length, cells.size());
        for (Cell cell : cells) {
            assertNotNull("note missing for " + cell.engine() + "/" + cell.scenario(), cell.note());
            assertFalse("blank note for " + cell.engine() + "/" + cell.scenario(),
                    cell.note().trim().isEmpty());
        }

        Set<String> keys = new HashSet<>();
        for (Cell cell : cells) {
            assertTrue("duplicate cell " + cell.engine() + "/" + cell.scenario(),
                    keys.add(cell.engine() + "/" + cell.scenario()));
        }
    }

    @Test
    public void engineIdsMatchCaseEngineConvention() {
        assertEquals("JUNIT4", Engine.JUNIT4.id());
        assertEquals("JUNIT5", Engine.JUNIT5.id());
        assertEquals("TESTNG", Engine.TESTNG.id());
        assertEquals("CUCUMBER", Engine.CUCUMBER.id());
        assertEquals("GENERIC", Engine.GENERIC.id());
    }

    @Test
    public void retryOnlyOnTestNg() {
        assertEquals(Support.SUPPORTED,
                LifecycleCompatibilityMatrix.support(Engine.TESTNG, Scenario.RETRY));
        for (Engine engine : new Engine[]{Engine.JUNIT4, Engine.JUNIT5, Engine.CUCUMBER, Engine.GENERIC}) {
            assertEquals(engine + " retry", Support.NOT_SUPPORTED,
                    LifecycleCompatibilityMatrix.support(engine, Scenario.RETRY));
        }
    }

    @Test
    public void parameterizedAndApiFailureSupportedByAll() {
        for (Engine engine : Engine.values()) {
            boolean expectedParameterized = engine != Engine.GENERIC;
            assertEquals(engine + " parameterized",
                    expectedParameterized,
                    LifecycleCompatibilityMatrix.isSupported(engine, Scenario.PARAMETERIZED));
            assertTrue(engine + " api failure",
                    LifecycleCompatibilityMatrix.isSupported(engine, Scenario.API_FAILURE));
        }
    }

    @Test
    public void parallelIsLimitedForAll() {
        for (Engine engine : Engine.values()) {
            assertEquals(engine + " parallel", Support.LIMITED,
                    LifecycleCompatibilityMatrix.support(engine, Scenario.PARALLEL));
            assertFalse(engine + " parallel must not count as directly supported",
                    LifecycleCompatibilityMatrix.isSupported(engine, Scenario.PARALLEL));
        }
    }

    @Test
    public void missingInputFailsFast() {
        assertThrows(NullPointerException.class,
                () -> LifecycleCompatibilityMatrix.cell(null, Scenario.RETRY));
        assertThrows(NullPointerException.class,
                () -> LifecycleCompatibilityMatrix.cell(Engine.JUNIT4, null));
        assertNotNull(LifecycleCompatibilityMatrix.cell(Engine.JUNIT4, Scenario.RETRY));
    }
}
