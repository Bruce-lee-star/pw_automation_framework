package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepIdempotency;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.runtime.AgentRuntimeContext;
import com.microsoft.playwright.BrowserType;

import java.util.List;

/**
 * {@link BrowserToolHost} 的真实实现：交互式会话复用 {@link RouteTestBedHarness}，
 * 批量执行复用 {@link AgentDriver} 的唯一编排模板。
 *
 * <p>所有目标都必须先通过隔离靶场的沙箱校验（file:// / loopback / 显式 allow-list），
 * 因此 MCP 工具不会把助手带到未批准的主机。观测提供方与执行通道同源同页面，
 * 保证「定位」与「动作」看到的是同一份实时页面状态。</p>
 */
public final class PlaywrightBrowserToolHost implements BrowserToolHost {

    private final RouteTestBedHarness harness;
    private final AgentDriver driver;

    /** 单语言环境（无 NLS 目录），启动参数复用框架配置。 */
    public PlaywrightBrowserToolHost() {
        this(null, null);
    }

    /**
     * @param nls 多语言目录；{@code null} 表示单语言
     */
    public PlaywrightBrowserToolHost(NlsCatalog nls) {
        this(nls, null);
    }

    /**
     * @param nls           多语言目录；{@code null} 表示单语言
     * @param launchOptions 浏览器启动参数；{@code null} 表示复用框架配置（channel / executablePath）
     */
    public PlaywrightBrowserToolHost(NlsCatalog nls, BrowserType.LaunchOptions launchOptions) {
        this.harness = new RouteTestBedHarness(nls, launchOptions);
        this.driver = new AgentDriver(harness, StepIdempotency.none(), AgentRuntimeContext.empty(), null);
    }

    @Override
    public BrowserCommandChannel open(String url) {
        return harness.acquire(url);
    }

    @Override
    public void close(BrowserCommandChannel channel) {
        harness.release(channel);
    }

    @Override
    public PageObservationProvider observationProvider() {
        return harness.observationProvider();
    }

    @Override
    public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
        return driver.run(plan, List.of(), targetUrl);
    }

    @Override
    public void closeAll() {
        harness.closeAll();
    }
}
