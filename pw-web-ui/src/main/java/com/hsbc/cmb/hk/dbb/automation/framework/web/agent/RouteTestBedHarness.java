package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundEgressProxy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundRequestGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotBounds;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.harness.IsolationHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.CloseGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap.PlaywrightContextSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap.PlaywrightInitializer;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap.PlaywrightLaunchPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.WebSocketRoute;
import com.microsoft.playwright.options.Proxy;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.List;

/**
 * 隔离靶场 SPI 的 Playwright 实现（设计 §3.1.2.1 / R4 / R8）。
 *
 * <p>为分析期 / 受控验证在<b>独立</b>的 Playwright 浏览器实例中提供 {@link BrowserCommandChannel}
 * —— 不复用生产浏览器管理（{@code BrowserStartupImpl}/{@code PlaywrightRuntime}），从而与回归环境
 * 逻辑隔离，契合"分析 / 重放仅在靶场"的设计意图。</p>
 *
 * <p>生命周期：首个 {@link #acquire(String)} 惰性创建 Playwright 实例并启动 chromium；每次 acquire
 * 新建独立 {@code BrowserContext} + {@code Page} 并导航到 targetUrl；{@link #release(BrowserCommandChannel)}
 * 关闭该通道的页面/上下文/浏览器；当所有通道释放完毕后关闭 Playwright 实例，避免 Node 子进程泄漏。</p>
 */
public final class RouteTestBedHarness implements IsolationHarness {

    private static final Logger LOGGER = LoggerFactory.getLogger(RouteTestBedHarness.class);

    /** 回退开关：{@code modern}（默认）走 LaunchPlan/ContextSpec；{@code legacy} 走旧启动/旧 context。 */
    static final String BROWSER_PLAN_PROPERTY = "pw.mcp.browser.plan";

    /** 两条浏览器启动路径的显式模式；非法值 fail-closed，避免拼错后静默走错路径。 */
    enum BrowserPlanMode {
        MODERN,
        LEGACY
    }

    static BrowserPlanMode browserPlanMode() {
        String raw = System.getProperty(BROWSER_PLAN_PROPERTY, "modern");
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "", "modern" -> BrowserPlanMode.MODERN;
            case "legacy" -> BrowserPlanMode.LEGACY;
            default -> throw new IllegalArgumentException(
                    "Unsupported " + BROWSER_PLAN_PROPERTY + ": " + raw + " (expected modern/legacy)");
        };
    }

    /** 惰性创建的 Playwright 实例；teardown 与 acquire 可能来自不同线程，故 volatile。 */
    private volatile Playwright playwright;
    /**
     * 已打开的通道：写侧（acquire 的 worker）与读侧（取消收口 / teardown）不是同一个线程，
     * 普通 ArrayList 在并发 add/remove 上既会丢条目也会抛越界。
     */
    private final List<PlaywrightChannel> open = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 多语言目录（可选）：注入后靶场通道即可直接执行带 NLS key 的定位符（设计 §4.7）。 */
    private final NlsCatalog nls;
    /** 显式启动参数；null 表示按框架配置解析（支持本地 Chrome / Edge）。 */
    private final BrowserType.LaunchOptions launchOptions;
    /** 最近一次 acquire 创建的页面（供观察提供方复用，保证「执行」与「观察」同源同页面）。 */
    private volatile Page lastPage;
    /**
     * 会话<b>状态</b>锁：只保护 {@link #open}、{@link #lastPage}、{@link #playwright} 这几个字段的
     * 登记/摘除，绝不覆盖任何 Playwright 调用（create/launch/close 都是秒级阻塞）。
     */
    private final Object sessionLock = new Object();
    /**
     * 桥侧注入的逐请求守卫；为 null 时 WARN 模式仍然不设防（并如实告警）。
     *
     * <p>守卫必须在 context 建立时安装：{@code route} 只对新请求生效，晚装就漏掉首屏那一批。</p>
     */
    private volatile OutboundRequestGuard outboundGuard;

    /** 每个会话通道自己的出站代理：与通道同生命周期，受 {@link #sessionLock} 保护。 */
    private final Map<PlaywrightChannel, OutboundEgressProxy> sessionProxies = new IdentityHashMap<>();
    /** 启动串行点：创建 Playwright、启动 Browser、开 Context/Page、导航都在这把锁内，避免并发双重启动。 */
    private final Object launchLock = new Object();
    /** 正在启动的会话数（受 {@link #sessionLock} 保护）：存在启动中的会话时，release 不得顺手关掉 Playwright。 */
    private int launching;
    /** 会话代际（受 {@link #sessionLock} 保护）：closeAll 每次 +1，启动完成时用它判断“启动期间是否已被关停”。 */
    private long sessionEpoch;
    /** 启动闸门（测试注入点）：在资源就绪、登记进 open 之前被调用。 */
    private final LaunchGate launchGate;
    /** 逐动作超时：默认沿用 ActionTypePolicy；MCP 浏览器工具注入 web 配置 profile。 */
    private final TimeoutProfile timeoutProfile;

    public RouteTestBedHarness() {
        this(null, null);
    }

    public RouteTestBedHarness(NlsCatalog nls) {
        this(nls, null);
    }

    /**
     * @param launchOptions 浏览器启动参数；{@code null} 表示复用框架配置（channel / executablePath），
     *                      未配置时回退到 Playwright 自带 chromium
     */
    public RouteTestBedHarness(NlsCatalog nls, BrowserType.LaunchOptions launchOptions) {
        this(nls, launchOptions, () -> {
        });
    }

    /** MCP 浏览器工具：显式注入超时 profile；run_plan 不要使用本构造器。 */
    public RouteTestBedHarness(NlsCatalog nls, BrowserType.LaunchOptions launchOptions,
                               TimeoutProfile timeoutProfile) {
        this(nls, launchOptions, timeoutProfile, () -> {
        });
    }

    /**
     * @param launchGate 启动闸门：在“资源已就绪、尚未登记进 open”的那一刻执行，生产实现为空。
     *                   存在的唯一目的是让“启动中被 closeAll / release 打断”这条路径可被确定性覆盖——
     *                   否则只能靠人肉时序复现。
     */
    RouteTestBedHarness(NlsCatalog nls, BrowserType.LaunchOptions launchOptions, LaunchGate launchGate) {
        this(nls, launchOptions, TimeoutProfile.policyDefaults(), launchGate);
    }

    RouteTestBedHarness(NlsCatalog nls, BrowserType.LaunchOptions launchOptions,
                        TimeoutProfile timeoutProfile, LaunchGate launchGate) {
        this.nls = nls;
        this.launchOptions = launchOptions;
        this.timeoutProfile = Objects.requireNonNull(timeoutProfile, "timeoutProfile");
        this.launchGate = Objects.requireNonNull(launchGate, "launchGate");
    }

    /** 启动闸门（测试注入点）；生产构造器传空实现。 */
    @FunctionalInterface
    interface LaunchGate {
        void beforeRegister();
    }

    /** 靶场允许目标 origin 配置键；必须包含 scheme 和 host，可选端口。 */
    static final String ALLOWED_ORIGINS_KEY = RedirectValidationPolicy.ALLOWED_ORIGINS_KEY;

    @Override
    public BrowserCommandChannel acquire(String targetUrl) {
        rejectNonSandboxTarget(targetUrl);
        //  启动（create/launch/newContext/newPage/navigate）是 5–30s 的阻塞段，必须在独立启动锁内完成：
        //  以前整段都在 sessionLock 里，取消/收尾（release、closeAll）只能排在它后面，且没有任何超时，
        //  被超时放弃的 worker 会永久卡在 release 上（线程泄漏）。状态锁现在只做登记。
        synchronized (launchLock) {
            long epoch;
            synchronized (sessionLock) {
                launching++;
                epoch = sessionEpoch;
            }
            Browser browser = null;
            BrowserContext context = null;
            Playwright owner = null;
            boolean ownsPlaywright = false;
            OutboundEgressProxy sessionProxy = null;
            try {
                synchronized (sessionLock) {
                    owner = playwright;
                }
                if (owner == null) {
                    // 走统一入口：裸 Playwright.create() 会同步跑 cli.js install（无外网时卡到超时）
                    final Playwright created = PlaywrightInitializer.createPlaywrightWithoutBrowserInstall();
                    synchronized (sessionLock) {
                        if (sessionEpoch != epoch) {
                            // closeAll 在创建期间发生：不能把已关闭世代的实例装回去。
                            CloseGuard.closeQuietly("route-testbed-playwright", created);
                            throw new IllegalStateException(
                                    "testbed session was closed while playwright was starting");
                        }
                        if (playwright == null) {
                            playwright = created;
                            owner = created;
                            ownsPlaywright = true;
                        } else {
                            // 另一个启动先装上了实例：复用它的，线程本地这个立即释放。
                            owner = playwright;
                        }
                    }
                    if (!ownsPlaywright) {
                        CloseGuard.closeQuietly("route-testbed-playwright", created);
                    }
                }
                Browser.NewContextOptions contextOptions;
                if (browserPlanMode() == BrowserPlanMode.LEGACY) {
                    LOGGER.warn("MCP browser plan is LEGACY ({}); using pre-LaunchPlan path",
                            BROWSER_PLAN_PROPERTY);
                    browser = owner.chromium().launch(
                            WebMcpLaunchOptions.apply(resolveLegacyLaunchOptions()));
                    contextOptions = new Browser.NewContextOptions()
                            .setServiceWorkers(ServiceWorkerPolicy.BLOCK)
                            .setAcceptDownloads(true);
                } else {
                    PlaywrightLaunchPlan.Plan launchPlan = PlaywrightLaunchPlan.resolve(owner, launchOptions);
                    browser = launchPlan.browserType().launch(WebMcpLaunchOptions.apply(launchPlan.options()));
                    contextOptions = PlaywrightContextSpec.mcpBusinessAligned().toOptions();
                }
                //  出站闸下沉到网络层：路由层只看得见第一跳，服务端 302 之后的那一跳在浏览器网络栈
                //  内部完成，守卫一次都不会被调用（靶场实测，见 OutboundEgressProxy 类注释）。
                sessionProxy = attachEgressProxy(contextOptions);
                context = browser.newContext(contextOptions);
                if (RedirectValidationPolicy.guardMode() == RedirectValidationPolicy.RedirectGuardMode.STRICT) {
                    context.route("**", (Route route) -> {
                        if (RedirectValidationPolicy.isSandboxUrl(route.request().url())) {
                            route.resume();
                        } else {
                            LOGGER.warn("Blocked non-sandbox browser request (resourceType={})",
                                    route.request().resourceType());
                            route.abort();
                        }
                    });
                    context.routeWebSocket("**", (WebSocketRoute route) -> {
                        if (RedirectValidationPolicy.isSandboxWebSocketUrl(route.url())) {
                            route.connectToServer();
                        } else {
                            LOGGER.warn("Blocked non-sandbox WebSocket request");
                            route.close();
                        }
                    });
                } else if (outboundGuard != null) {
                    //  WARN 模式不再等于"不设防"：桥侧策略仍然逐请求生效，只是拦截方换成了它。
                    //  这样入口校验与网络层使用的是同一套判据，不会出现"门禁只在第一跳生效"。
                    OutboundRequestGuard guard = outboundGuard;
                    context.route("**", (Route route) -> {
                        String rejection = guard.rejection(route.request().url());
                        if (rejection == null) {
                            route.resume();
                        } else {
                            LOGGER.warn("Blocked outbound browser request (resourceType={}): {}",
                                    route.request().resourceType(), rejection);
                            route.abort();
                        }
                    });
                    context.routeWebSocket("**", (WebSocketRoute route) -> {
                        String rejection = guard.rejection(route.url());
                        if (rejection == null) {
                            route.connectToServer();
                        } else {
                            LOGGER.warn("Blocked outbound WebSocket: {}", rejection);
                            route.close();
                        }
                    });
                } else {
                    LOGGER.warn("Redirect guard WARN mode is enabled and no outbound guard is installed;"
                            + " outbound browser requests are not restricted");
                }
                Page page = context.newPage();
                page.navigate(targetUrl);
                PlaywrightChannel channel = new PlaywrightChannel(
                        page, browser, context, nls, SnapshotBounds.DEFAULT, timeoutProfile::timeoutMillis);
                //  闸门：只给测试用，用来把“启动中被 closeAll / release 打断”变成确定性时序。
                launchGate.beforeRegister();
                synchronized (sessionLock) {
                    if (sessionEpoch != epoch) {
                        // 启动期间有人 closeAll：不要把这套已经被关掉的资源登记进 open。
                        throw new IllegalStateException(
                                "testbed session was closed while the browser was starting");
                    }
                    this.lastPage = page;
                    open.add(channel);
                    if (sessionProxy != null) {
                        sessionProxies.put(channel, sessionProxy);
                        sessionProxy = null;
                    }
                }
                return channel;
            } catch (RuntimeException e) {
                if (sessionProxy != null) {
                    CloseGuard.closeQuietly("route-testbed-egress-proxy", sessionProxy);
                    sessionProxy = null;
                }
                CloseGuard.closeQuietly("route-testbed-context", context);
                CloseGuard.closeQuietly("route-testbed-browser", browser);
                //  本线程装上的实例若没被任何会话使用，必须在失败路径认领关闭：
                //  否则 epoch 失配后 playwright 字段会留下一个无人释放的驱动进程。
                //  不限于 ownsPlaywright：closeAll 在启动期间会把关闭责任交给本次 acquire，
                //  即使实例是更早的 launch 装上的，只要 open 为空，本次失败就是最后持有者。
                boolean closeOwner = false;
                synchronized (sessionLock) {
                    if (playwright == owner && open.isEmpty() && launching == 1) {
                        playwright = null;
                        closeOwner = true;
                    }
                }
                if (closeOwner) {
                    CloseGuard.closeQuietly("route-testbed-playwright", owner);
                }
                throw e;
            } finally {
                synchronized (sessionLock) {
                    launching--;
                }
            }
        }
    }

    /** 最近一次 acquire 的页面；未开会话时为 {@code null}。 */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP",
            justification = "Playwright Page 是活句柄，无法复制；调用方只读，关闭仍由通道/所有权收口")
    public Page lastPage() {
        return lastPage;
    }

    /** 正在启动的会话数：只给生命周期护栏用例自证“释放确实发生在启动中间”，生产代码不依赖。 */
    int inFlightLaunches() {
        synchronized (sessionLock) {
            return launching;
        }
    }

    /**
     * 靶场是否仍持有一个可用的 Playwright 实例（{@code false} 表示已被 release/closeAll 认领关闭）。
     *
     * <p>给生命周期护栏用例提供一条<b>不依赖驱动往返</b>的断言通道：驱动本身因环境原因断连时，
     * 调用页面 API 只能得到 {@code Playwright connection closed}，无法区分“被误关”与“驱动自己死了”。
     * 这里直接读状态位，判据只落在“release 有没有把实例认领走”。</p>
     */
    boolean hasPlaywrightInstance() {
        synchronized (sessionLock) {
            return playwright != null;
        }
    }

    /**
     * 只关掉“最近一次 acquire”的会话，而不是整个靶场。
     *
     * <p>取消一次工具调用不该连带拆掉其它页面（更不该关掉 Playwright 实例）：以前
     * {@code BrowserToolHost} 的默认实现是 {@code closeAll()}，于是“取消当前调用”= 全靶场报废。</p>
     */
    public void closeCurrentSession() {
        Page page = lastPage;
        if (page == null) {
            return;
        }
        PlaywrightChannel target = null;
        OutboundEgressProxy proxy = null;
        synchronized (sessionLock) {
            for (PlaywrightChannel channel : open) {
                if (channel.currentPage() == page) {
                    open.remove(channel);
                    proxy = sessionProxies.remove(channel);
                    lastPage = null;
                    target = channel;
                    break;
                }
            }
        }
        //  close 是 Playwright 调用，放锁外：取消路径不能因为别人正在启动浏览器而阻塞。
        if (target != null) {
            target.close();
            if (proxy != null) {
                proxy.close();
            }
        }
    }

    /**
     * 返回分析期页面观测提供方（设计 §4.6 ②），复用最近一次 {@link #acquire(String)} 创建的页面
     * 与已注入的 {@link NlsCatalog}。须先调用 {@code acquire(...)}。
     *
     * <p>观察提供方优先读取元素 {@code data-i18n} 作为跨语言稳定的 NLS key（见
     * {@link PlaywrightPageObservationProvider}），比"可访问名反查"更精确。</p>
     */
    /** 安装逐请求出站守卫；下一次 {@code acquire} 起生效，已建的会话不受影响。 */
    public void installOutboundGuard(OutboundRequestGuard guard) {
        this.outboundGuard = guard;
    }

    public PageObservationProvider observationProvider() {
        if (lastPage == null) {
            throw new IllegalStateException("acquire(String) must be called before observationProvider()");
        }
        return new PlaywrightPageObservationProvider(lastPage, nls);
    }

    @Override
    public void release(BrowserCommandChannel channel) {
        if (!(channel instanceof PlaywrightChannel pc)) {
            return;
        }
        Playwright idle = null;
        OutboundEgressProxy proxy;
        synchronized (sessionLock) {
            open.remove(pc);
            proxy = sessionProxies.remove(pc);
            if (lastPage != null && lastPage == pc.currentPage()) {
                lastPage = null;
            }
            //  只有“没有通道、也没有启动中的会话”时才轮到关 Playwright：
            //  否则会把别人正在启动/刚启动的实例关掉。
            if (open.isEmpty() && launching == 0 && playwright != null) {
                idle = playwright;
                playwright = null;
            }
        }
        pc.close();
        //  代理与通道同生命周期：只关本通道自己的那个，其它会话的代理不受影响。
        if (proxy != null) {
            proxy.close();
        }
        if (idle != null) {
            CloseGuard.closeQuietly("route-testbed-playwright", idle);
        }
    }

    /**
     * 与 MCP 桥 {@code McpConfig#OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY} 同键的只读投影；
     * pw-mcp-runtime 在本模块是 test 作用域，不能从 main 代码直接引用其配置类。
     */
    private static final String ALLOW_LOOPBACK_PROPERTY = "pw.mcp.outbound.testAllowLoopback";

    private static OutboundEgressProxy.AddressGuard addressGuard() {
        return OutboundEgressProxy.blockInternalAddresses(
                Boolean.parseBoolean(System.getProperty(ALLOW_LOOPBACK_PROPERTY, "false")));
    }

    /**
     * STRICT 模式的网络层判据：沙箱 origin 白名单与共用解析级判据
     * （{@link OutboundEgressProxy#validateResolvedHost}，即 MCP 侧 {@code OutboundUrlPolicy} 的
     * DNS/IP 段口径）<b>必须同时成立</b>，不能二选一——只判字符串会放过"白名单域名被 DNS 翻到内网"。
     */
    static OutboundRequestGuard strictEgressGuard() {
        return url -> {
            if (!RedirectValidationPolicy.isSandboxUrl(url)) {
                return "not a sandbox origin";
            }
            URI uri;
            try {
                uri = new URI(url);
            } catch (URISyntaxException e) {
                return "outbound policy rejected the target";
            }
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                //  沙箱白名单已核过 fixture 根目录；file URL 不经过出站代理。
                return null;
            }
            String host = stripBrackets(uri.getHost());
            if (host == null || host.isBlank()) {
                return "outbound policy rejected the target";
            }
            //  固定原因，不回显异常文本与 URL 查询串（避免把凭据带进日志）。
            return OutboundEgressProxy.validateResolvedHost(host, addressGuard()) == null
                    ? null : "outbound policy rejected the target";
        };
    }

    /**
     * 给本会话装出站代理闸：代理成为浏览器唯一的出网路径，判定与路由层守卫<b>同一套判据</b>。
     *
     * <p>为什么非它不可：{@code context.route("**")} 只拦得住浏览器发起的第一跳，302 之后那一跳
     * 在浏览器网络栈内部完成；{@code route.fetch(maxRedirects=0)} 也收不回跟随。代理在请求真正
     * 出网前判定，跳多少次都在它下面。没有守卫可用时（纯离线用例）不装，避免给每个会话白起线程。</p>
     */
    OutboundEgressProxy attachEgressProxy(Browser.NewContextOptions options) {
        OutboundRequestGuard egressGuard;
        if (RedirectValidationPolicy.guardMode() == RedirectValidationPolicy.RedirectGuardMode.STRICT) {
            //  桥侧已装守卫时（OutboundUrlPolicy 全量判据）一并叠加，STRICT 下一条都不能少。
            OutboundRequestGuard bridgeGuard = outboundGuard;
            OutboundRequestGuard strict = strictEgressGuard();
            egressGuard = bridgeGuard == null ? strict : url -> {
                String rejection = strict.rejection(url);
                return rejection != null ? rejection : bridgeGuard.rejection(url);
            };
        } else {
            egressGuard = outboundGuard;
        }
        if (egressGuard == null) {
            return null;
        }
        OutboundEgressProxy proxy;
        try {
            proxy = OutboundEgressProxy.start(egressGuard, addressGuard());
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the outbound egress proxy", e);
        }
        try {
            //  <-loopback> 去掉 Chromium 对 127.0.0.1 的隐式直连：靶场与业务 fixture 全在回环上，
            //  保留隐式直连等于对本机流量完全不设防。
            options.setProxy(new Proxy(proxy.url()).setBypass("<-loopback>"));
        } catch (RuntimeException e) {
            proxy.close();
            throw e;
        }
        return proxy;
    }

    /** 强制关闭所有通道与 Playwright 实例（测试 teardown / 桥收尾兜底）。 */
    public void closeAll() {
        List<PlaywrightChannel> closing;
        List<OutboundEgressProxy> closingProxies;
        Playwright idle;
        synchronized (sessionLock) {
            sessionEpoch++;
            closing = new ArrayList<>(open);
            open.clear();
            closingProxies = new ArrayList<>(sessionProxies.values());
            sessionProxies.clear();
            lastPage = null;
            //  L4：启动中的 acquire 正在同一 Playwright 实例上 launch/newContext。closeAll
            //  此时置空并在锁外关闭实例，会和启动线程并发驱动它。把关闭交给 acquire 的
            //  失败路径（它发现 epoch 失配、且 open 为空时自行认领）。
            if (launching == 0) {
                idle = playwright;
                playwright = null;
            } else {
                idle = null;
                LOGGER.info("closeAll deferred Playwright close to the in-flight acquire (epoch={})",
                        sessionEpoch);
            }
        }
        //  所有 Playwright 调用都在锁外：close 慢不会把并发 acquire 挡在门外。
        for (PlaywrightChannel pc : closing) {
            pc.close();
        }
        if (idle != null) {
            CloseGuard.closeQuietly("route-testbed-playwright", idle);
        }
        //  代理与 Context 同生命周期：监听端口和在途套接字都要回收，否则 closeAll 之后
        //  还会留下"一个没人用的代理端口 + 若干卡住的 relay 线程"。
        for (OutboundEgressProxy proxy : closingProxies) {
            proxy.close();
        }
    }

    /** 测试：仍挂着的会话代理数（每个已登记通道对应一个，启动失败或释放后为 0）。 */
    int egressProxyCount() {
        synchronized (sessionLock) {
            return sessionProxies.size();
        }
    }

    /** 测试：指定通道是否持有自己的出站代理。 */
    boolean hasEgressProxy(PlaywrightChannel channel) {
        synchronized (sessionLock) {
            return sessionProxies.containsKey(channel);
        }
    }

    /**
     * 启动参数解析：显式注入优先；否则复用生产启动配置，使 MCP 工具与真实回归使用同一浏览器。
     * 只投影配置，不触碰生产浏览器生命周期；{@code chrome/edge} 统一归一到 Chromium 引擎。
     */
    BrowserType.LaunchOptions resolveLaunchOptions() {
        return browserPlanMode() == BrowserPlanMode.LEGACY
                ? resolveLegacyLaunchOptions()
                : PlaywrightLaunchPlan.resolveOptions(launchOptions);
    }

    /**
     * 旧启动参数路径，仅供 {@code pw.mcp.browser.plan=legacy} 回退；行为与改造前保持一致：
     * 固定 Chromium 引擎，只覆盖 headless / channel / executablePath。
     */
    BrowserType.LaunchOptions resolveLegacyLaunchOptions() {
        if (launchOptions != null) {
            return launchOptions;
        }
        PlaywrightConfigManager config = PlaywrightConfigManager.config();
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions()
                .setHeadless(config == null || config.isHeadless());
        if (config == null) {
            return options;
        }
        String channel = config.getBrowserChannel();
        if (channel != null && !channel.isBlank()) {
            options.setChannel(channel);
        }
        String executablePath = config.getBrowserExecutablePath();
        if (executablePath != null && !executablePath.isBlank()) {
            options.setExecutablePath(Paths.get(executablePath.trim()));
        }
        return options;
    }

    /**
     * fail-closed 靶场沙箱护栏（R4/R8 运行期落点）：受控重放/验证只能指向
     * fixture 根目录中的 file:// URL 或 {@link #ALLOWED_ORIGINS_KEY} 显式列出的完整 origin；
     * 其余网络主机一律拒绝，确保隔离靶场不会被误指向生产环境。
     */
    static void rejectNonSandboxTarget(String targetUrl) {
        if (targetUrl == null || targetUrl.isBlank()) {
            throw new TestBedTargetRejectedException("<blank>", ALLOWED_ORIGINS_KEY);
        }
        if (RedirectValidationPolicy.isSandboxUrl(targetUrl)) {
            return;
        }
        String host;
        try {
            URI uri = new URI(targetUrl);
            host = stripBrackets(uri.getHost());
        } catch (URISyntaxException e) {
            host = targetUrl;
        }
        throw new TestBedTargetRejectedException(host, ALLOWED_ORIGINS_KEY);
    }

    /** IPv6 字面量在 {@link URI#getHost()} 中带方括号，诊断输出时去掉方括号。 */
    private static String stripBrackets(String host) {
        if (host == null) {
            return null;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
