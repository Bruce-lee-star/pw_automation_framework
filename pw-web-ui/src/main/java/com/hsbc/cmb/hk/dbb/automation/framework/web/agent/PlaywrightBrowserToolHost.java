package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundRequestGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepIdempotency;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.runtime.AgentRuntimeContext;
import com.microsoft.playwright.BrowserType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger LOGGER = LoggerFactory.getLogger(PlaywrightBrowserToolHost.class);

    /** 交互式会话（open_page / 页面工具）专用靶场。 */
    private final RouteTestBedHarness harness;
    /**
     * 批量执行专用靶场：{@code run_plan} 会把自己的页面写成“最近一次页面”，
     * 与交互会话共用同一个 harness 时，交互侧随后的定位会指到批量执行已释放的页面上。
     */
    private final RouteTestBedHarness planHarness;
    private final AgentDriver driver;
    /**
     * 两类会话各自的收口动作。拆成可注入的 Runnable 是为了让"取消 run_plan 绝不碰交互会话"
     * 能被离线断言（RouteTestBedHarness 是 final 且需要真实浏览器，无法在单测里 spy）。
     * 生产路径恒为对应 harness 的 {@code closeCurrentSession()}。
     */
    private final Runnable interactiveSessionCloser;
    private final Runnable planSessionCloser;

    /** 单语言环境（无 NLS 目录），启动参数复用框架配置。 */
    public PlaywrightBrowserToolHost() {
        this((NlsCatalog) null, (BrowserType.LaunchOptions) null);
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
        RouteTestBedHarness.BrowserPlanMode mode = RouteTestBedHarness.browserPlanMode();
        LOGGER.info("MCP browser plan is {} ({}), interactive and run_plan harnesses share it",
                mode, RouteTestBedHarness.BROWSER_PLAN_PROPERTY);
        this.harness = new RouteTestBedHarness(nls, launchOptions, TimeoutProfile.webConfig());
        this.planHarness = new RouteTestBedHarness(nls, launchOptions, TimeoutProfile.policyDefaults());
        this.driver = new AgentDriver(planHarness, StepIdempotency.none(), AgentRuntimeContext.empty(), null);
        this.interactiveSessionCloser = harness::closeCurrentSession;
        this.planSessionCloser = planHarness::closeCurrentSession;
    }

    /** 测试用：只注入两类会话的收口动作，不创建真实靶场/浏览器。 */
    PlaywrightBrowserToolHost(Runnable interactiveSessionCloser, Runnable planSessionCloser) {
        this.harness = null;
        this.planHarness = null;
        this.driver = null;
        this.interactiveSessionCloser = interactiveSessionCloser;
        this.planSessionCloser = planSessionCloser;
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

    /**
     * 取消只收口“当前交互会话”，绝不 {@code closeAll()}。
     *
     * <p>{@link BrowserToolHost} 的默认实现是关掉所有通道与整个 Playwright 实例，那等于
     * “取消一次调用就报废整个靶场”；而且它会在 worker 线程上执行，此时其它会话仍在被驱动。</p>
     */
    @Override
    public void cancelCurrentSession() {
        interactiveSessionCloser.run();
    }

    /**
     * 只收口 run_plan 的独立靶场，绝不碰交互 harness.lastPage。
     *
     * <p>交互与 plan 是两份 {@link RouteTestBedHarness}（同一 launch 计划、不同会话）；取消
     * run_plan 时若误关交互侧，随后 snapshot/locate 会指向已释放页面。这里只驱动 plan 那一份。</p>
     */
    @Override
    public void cancelPlanSession() {
        planSessionCloser.run();
    }

    @Override
    public void installOutboundGuard(OutboundRequestGuard guard) {
        harness.installOutboundGuard(guard);
        //  批量执行用的是另一个 harness（同一份 launch 计划、不同会话）：漏装等于给 run_plan 留后门。
        planHarness.installOutboundGuard(guard);
    }

    public void closeAll() {
        if (harness != null) {
            harness.closeAll();
        }
        if (planHarness != null) {
            planHarness.closeAll();
        }
    }
}
