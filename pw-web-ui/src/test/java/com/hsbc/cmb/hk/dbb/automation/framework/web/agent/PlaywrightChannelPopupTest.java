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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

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
        RouteTestBedHarness harness = new RouteTestBedHarness(null, localBrowserOptions());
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

    /** 本机优先 Chrome，其次 Edge；都没有时返回 null 交给框架配置（回退自带 chromium）。 */
    private static BrowserType.LaunchOptions localBrowserOptions() {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = firstExisting(
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe");
        if (chrome != null) {
            return options.setChannel("chrome").setExecutablePath(Path.of(chrome));
        }
        String edge = firstExisting(
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe");
        if (edge != null) {
            return options.setChannel("msedge").setExecutablePath(Path.of(edge));
        }
        return null;
    }

    private static String firstExisting(String... paths) {
        for (String path : paths) {
            if (Files.isRegularFile(Path.of(path))) {
                return path;
            }
        }
        return null;
    }
}
