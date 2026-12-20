package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepDriver;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScope;

import com.microsoft.playwright.BrowserType;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

/**
 * popup 新页面捕获与切换（v3.13，P0 第 4 项 Frame 生命周期）：window.open 弹出的新页面经
 * {@link PlaywrightChannel} 的 onPopup 捕获；{@code SWITCH_TO_POPUP} 命令把驱动目标切到该 popup，
 * 后续命令在 popup 页面上执行。浏览器不可用时按 {@code assume} 跳过，不阻塞构建。
 */
public class PlaywrightChannelPopupTest {

    private static String resolveFixtureUrl() {
        return TestBedFixtureSupport.url(PlaywrightChannelPopupTest.class,
                "/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/popup-harness.html");
    }

    @Test
    public void clickTriggersPopupAndDriverSwitchesToIt() {
        //  显式走本地 Chrome/Edge：仅靠框架配置时本机没有对应 chromium，用例会永远落在 assume 里跳过，
        //  等于 popup 等待路径没有任何自动化证据。
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge", options != null);
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options);
        try {
            BrowserCommandChannel ch = harness.acquire(resolveFixtureUrl());
            StepPlan plan = new StepPlan(1, "popup-plan", List.of(
                    Command.click(LocatorSpec.css("#open")),
                    Command.switchToPopup(),
                    Command.assertVisible(LocatorSpec.css("#open"))
            ), ParamScope.EMPTY, List.of());
            List<CommandResult> results = StepDriver.execute(plan, ch);
            assertEquals(3, results.size());
            assertTrue(results.get(0).success());
            assertTrue(results.get(1).message(), results.get(1).success());
            assertTrue(results.get(2).success());
        } catch (Exception e) {
            assumeNoException("Playwright browser unavailable", e);
        } finally {
            harness.closeAll();
        }
    }
}
