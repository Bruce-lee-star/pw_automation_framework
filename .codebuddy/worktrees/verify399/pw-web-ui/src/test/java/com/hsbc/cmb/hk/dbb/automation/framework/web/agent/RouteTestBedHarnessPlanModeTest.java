package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** 回退开关必须显式、可测试，且拼错时 fail-closed。 */
public class RouteTestBedHarnessPlanModeTest {

    private final String previous = System.getProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY);

    @After
    public void restoreProperty() {
        if (previous == null) {
            System.clearProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY);
        } else {
            System.setProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY, previous);
        }
    }

    @Test
    public void defaultIsModern() {
        System.clearProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY);
        assertEquals(RouteTestBedHarness.BrowserPlanMode.MODERN, RouteTestBedHarness.browserPlanMode());
    }

    @Test
    public void legacyIsExplicit() {
        System.setProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY, "legacy");
        assertEquals(RouteTestBedHarness.BrowserPlanMode.LEGACY, RouteTestBedHarness.browserPlanMode());
    }

    @Test(expected = IllegalArgumentException.class)
    public void unknownModeFailsClosed() {
        System.setProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY, "leagcy");
        RouteTestBedHarness.browserPlanMode();
    }
}
