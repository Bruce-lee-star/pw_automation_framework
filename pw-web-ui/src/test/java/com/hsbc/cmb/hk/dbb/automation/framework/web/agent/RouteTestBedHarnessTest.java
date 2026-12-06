package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.fail;

/**
 * RouteTestBed 靶场沙箱护栏单元测试（A 部分）：仅校验目标主机准入策略，
 * 不触发 Playwright 启动，故不依赖真实浏览器。
 */
public class RouteTestBedHarnessTest {

    @After
    public void resetAllowList() {
        // ConfigReader 边界：clearProperty 不保证回落，须显式置默认空串
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, "");
        System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, "");
    }

    @Test
    public void fileFixtureWithinConfiguredRootIsAllowed() throws Exception {
        Path root = Files.createTempDirectory("pw-testbed-fixture");
        Path fixture = Files.writeString(root.resolve("fixture.html"), "<html></html>");
        try {
            System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, root.toString());
            RouteTestBedHarness.rejectNonSandboxTarget(fixture.toUri().toString());
        } finally {
            Files.deleteIfExists(fixture);
            Files.deleteIfExists(root);
        }
    }

    @Test
    public void loopbackHostIsAllowed() {
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY,
                "http://localhost:8080, http://127.0.0.1, http://[::1]:8080");
        RouteTestBedHarness.rejectNonSandboxTarget("http://localhost:8080/app");
        RouteTestBedHarness.rejectNonSandboxTarget("http://127.0.0.1/x");
        RouteTestBedHarness.rejectNonSandboxTarget("http://[::1]:8080/x");
    }

    @Test
    public void productionHostIsRejected() {
        assertRejected("https://prod.example.com/login");
    }

    @Test
    public void blankOrNullTargetIsRejected() {
        assertRejected("");
        assertRejected(null);
    }

    @Test
    public void malformedTargetIsRejected() {
        assertRejected("not-a-uri:::");
    }

    @Test
    public void allowListedOriginsAreAllowedAndOthersRejected() {
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY,
                "https://sandbox.example.com, http://10.0.0.5");
        RouteTestBedHarness.rejectNonSandboxTarget("https://sandbox.example.com/x");
        RouteTestBedHarness.rejectNonSandboxTarget("http://10.0.0.5/y");
        assertRejected("https://evil.example.org/z");
    }

    private void assertRejected(String target) {
        try {
            RouteTestBedHarness.rejectNonSandboxTarget(target);
            fail("expected TestBedTargetRejectedException for target=[" + target + "]");
        } catch (TestBedTargetRejectedException expected) {
            // 期望拒绝
        }
    }
}
