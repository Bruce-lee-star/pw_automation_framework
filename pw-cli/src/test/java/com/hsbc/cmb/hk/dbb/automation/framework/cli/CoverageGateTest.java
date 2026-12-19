package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class CoverageGateTest {

    private static CoverageReport report(int lineCovered, int lineMissed,
                                         int branchCovered, int branchMissed) {
        return new CoverageReport(List.of(new CoverageReport.Module(
                "pw-core", lineCovered, lineMissed, branchCovered, branchMissed, 8, 2)));
    }

    @Test
    public void defaultsAllowTheMeasuredBaseline() {
        CoverageGate gate = new CoverageGate(CoverageGate.DEFAULT_MIN_LINE, CoverageGate.DEFAULT_MIN_BRANCH);

        assertTrue(gate.violations(report(666, 334, 568, 432)).isEmpty());
        assertEquals("行>=60%，分支>=50%", gate.describe());
    }

    @Test
    public void lineBelowFloorIsReported() {
        List<String> violations = new CoverageGate(60, 50).violations(report(50, 50, 90, 10));

        assertEquals(1, violations.size());
        assertTrue(violations.get(0), violations.get(0).contains("行覆盖率 50.0% 低于下限 60%"));
    }

    @Test
    public void branchBelowFloorIsReported() {
        List<String> violations = new CoverageGate(60, 50).violations(report(90, 10, 40, 60));

        assertEquals(1, violations.size());
        assertTrue(violations.get(0), violations.get(0).contains("分支覆盖率 40.0% 低于下限 50%"));
    }

    @Test
    public void exactFloorPasses() {
        assertTrue(new CoverageGate(80, 75).violations(report(80, 20, 75, 25)).isEmpty());
    }

    @Test
    public void unknownCoverageFailsClosed() {
        List<String> violations = new CoverageGate(60, 50).violations(report(0, 0, 0, 0));

        assertEquals(2, violations.size());
        assertTrue(violations.get(0).contains("无法判定"));
        assertTrue(violations.get(1).contains("无法判定"));
    }

    @Test
    public void optionsOverrideTheDefaults() {
        CoverageGate gate = CoverageGate.from(CliOptions.parse(
                new String[]{"--min-line", "70", "--min-branch", "40"}, 0));

        assertEquals(70, gate.minLinePercent());
        assertEquals(40, gate.minBranchPercent());
    }

    @Test
    public void outOfRangeFloorIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> CoverageGate.from(CliOptions.parse(
                new String[]{"--min-line", "101"}, 0)));
        assertThrows(IllegalArgumentException.class, () -> CoverageGate.from(CliOptions.parse(
                new String[]{"--min-branch", "-1"}, 0)));
    }
}
