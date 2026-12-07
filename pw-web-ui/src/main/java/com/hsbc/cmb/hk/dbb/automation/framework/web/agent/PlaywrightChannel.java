package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotBounds;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotEnvelope;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.CloseGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.webmcp.WebMcpAccess;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command.ActionType.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * BrowserCommandChannel 的 Playwright 真实现（设计 3.1.3 / 4.1 / 4.5）。
 *
 * <p>把 pw-core 的类型化命令翻译为 Playwright 原语。仅暴露类型化操作，不向调用方暴露任何
 * evaluate / run_code_unsafe 入口（R2 红线由契约层保证）。</p>
 *
 * <p>快照来自 Playwright ARIA 快照（page.ariaSnapshot()），与 Playwright MCP 同源：仅枚举带
 * role/name 的可访问节点，天然契合 Role-First 定位；同时是语义化、数据最小化视图（R1/R7），
 * 不采集无关 DOM 文本。禁用态在快照中以 [disabled] 标注。</p>
 *
 * <p>定位翻译遵循 Role-First 梯队：ROLE 到 getByRole(role,{name})；TEST_ID 到 getByTestId；
 * ID 到 #id；TEXT 到 getByText；CSS 到 locator。</p>
 *
 * <p>本类由 RouteTestBedHarness（隔离靶场）创建与释放，不耦合生产浏览器生命周期，
 * 从而与回归环境逻辑隔离（R4/R8）。</p>
 */
public final class PlaywrightChannel implements BrowserCommandChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger(PlaywrightChannel.class);

    /**
     * 当前驱动页面。popup 切页会重写本字段，故声明 volatile：读侧（快照 / WebMCP）与写侧
     * 不共享同一把锁时也能立即看到切换结果，且不引入"部分同步"的静态检查告警。
     */
    private volatile Page page;
    private final Browser browser;
    private final BrowserContext context;
    /** 多语言目录（可选）：把 role 定位里的 NLS key 解析为当前语言文案（设计 §4.7）。 */
    private final NlsCatalog nls;
    /** 快照资源上界（§4.2）；默认 {@link SnapshotBounds#DEFAULT}。 */
    private final SnapshotBounds bounds;
    /**
     * 逐动作超时解析（§4.1 / P0 第 3 项运行期施加）：把 {@link ActionTypePolicy} 的
     * {@code defaultTimeout} 真正注入到每个 Playwright 调用；生产默认取策略元数据，
     * 测试可注入极短超时以确定性验证运行期超时生效。
     */
    private final TimeoutResolver timeoutResolver;
    /** 通道会话所有权（P0 第 4 项 · 并发所有权）：保证同一 page 会话的命令独占串行执行。 */
    private final SessionOwnership ownership;
    /** 捕获的 popup 新页面（P0 第 4 项 · Frame 生命周期）：click 触发 window.open 后由 onPopup 填充。 */
    private final List<Page> receivedPopups = new CopyOnWriteArrayList<>();
    /** 本通道内的快照序号，动作后每次重新快照单调递增。 */
    private long snapshotVersion;
    /** 最近一次 aria snapshot 的纯文本节点；仅展示层使用，不进 Snapshot 树 / 指纹。 */
    private volatile List<String> ariaTextLines = List.of();
    private final String contextId = "ctx-" + Integer.toHexString(System.identityHashCode(this));
    private String pageId = "page-" + Integer.toHexString(System.identityHashCode(this));

    /** 逐动作超时解析策略：运行期把元数据 defaultTimeout 施加到 Playwright 调用。 */
    @FunctionalInterface
    interface TimeoutResolver {
        long timeoutMillis(Command.ActionType action);
    }

    private static final TimeoutResolver DEFAULT_TIMEOUT_RESOLVER =
            a -> ActionTypePolicy.of(a).defaultTimeout().toMillis();

    PlaywrightChannel(Page page, Browser browser, BrowserContext context) {
        this(page, browser, context, null);
    }

    /**
     * @param nls 多语言目录；{@code null} 表示单语言（定位符里只有字面文案）
     */
    PlaywrightChannel(Page page, Browser browser, BrowserContext context, NlsCatalog nls) {
        this(page, browser, context, nls, SnapshotBounds.DEFAULT);
    }

    /** 包内构造器：可注入资源上界（有界协议测试 / 大页面显式放宽）。 */
    PlaywrightChannel(Page page, Browser browser, BrowserContext context, NlsCatalog nls, SnapshotBounds bounds) {
        this(page, browser, context, nls, bounds, DEFAULT_TIMEOUT_RESOLVER);
    }

    /** 包内构造器：额外注入超时解析（真实浏览器超时测试用极短超时确定性验证）。 */
    PlaywrightChannel(Page page, Browser browser, BrowserContext context, NlsCatalog nls,
                      SnapshotBounds bounds, TimeoutResolver timeoutResolver) {
        this(page, browser, context, nls, bounds, timeoutResolver, SessionOwnership.locked());
    }

    /** 包内构造器：额外注入会话所有权（并发所有权测试可注入自定义实现）。 */
    PlaywrightChannel(Page page, Browser browser, BrowserContext context, NlsCatalog nls,
                      SnapshotBounds bounds, TimeoutResolver timeoutResolver, SessionOwnership ownership) {
        this.page = page;
        this.browser = browser;
        this.context = context;
        this.nls = nls;
        this.bounds = bounds;
        this.timeoutResolver = timeoutResolver;
        this.ownership = ownership;
        // Frame 生命周期（P0 第 4 项）：注册 popup 捕获，使 window.open 弹出的新页面可被驱动捕获
        page.onPopup(popup -> receivedPopups.add(popup));
    }

    private long timeoutFor(Command.ActionType action) {
        return timeoutResolver.timeoutMillis(action);
    }

    @Override
    public synchronized Snapshot snapshot() {
        long version = ++snapshotVersion;
        String url;
        try {
            url = page.url();
        } catch (RuntimeException e) {
            url = "<unknown>";
        }
        // 采集异常不再静默返回「空快照」（会被误当作「页面确实没有元素」），
        // 而是明确标注 UNSUPPORTED，交由 SnapshotVerifier 的 fail-closed 门禁处理。
        String raw;
        try {
            raw = page.ariaSnapshot();
        } catch (RuntimeException e) {
            ariaTextLines = List.of();
            SnapshotEnvelope envelope = SnapshotEnvelope.unsupported(
                    contextId, pageId, "main", version,
                    "ARIA_COLLECTION_FAILED: " + e.getClass().getSimpleName());
            return new Snapshot(url, List.of(), envelope);
        }
        ariaTextLines = extractTextLines(raw);
        return AriaSnapshotParser.parse(raw, url, contextId, pageId, "main", version, bounds).snapshot();
    }

    @Override
    public List<String> ariaTextLines() {
        return List.copyOf(ariaTextLines);
    }

    // ==================== WebMCP（页面自述工具，主 frame + 可读子 frame） ====================

    /**
     * 列出当前页注册的 WebMCP 工具（主 frame + 子 frame）。
     *
     * <p>浏览器未开启 {@code --enable-features=WebMCP}（见 {@link WebMcpLaunchOptions}）或主 frame
     * 不允许访问时，显式转成 {@code supported=false}，避免上层把"能力缺失"误读成"页面没有工具"。
     * 子 frame 读取失败只计入 {@code framesFailed}。列举是总预算，所有 frame 共享同一截止时间。</p>
     */
    @Override
    public WebMcpListing webMcpTools(long timeoutMillis) {
        try {
            return WebMcpAccess.listing(currentPage(), timeoutMillis);
        } catch (RuntimeException e) {
            return WebMcpListing.unsupported(WebMcpAccess.describe(e));
        }
    }

    /** 调用主 frame 的 WebMCP 工具（便捷入口）。 */
    @Override
    public WebMcpCallResult callWebMcpTool(String name, Map<String, Object> input, long timeoutMillis) {
        return callWebMcpTool(WebMcpTool.MAIN_FRAME, name, input, timeoutMillis);
    }

    /**
     * 调用指定 frame 的 WebMCP 工具。
     *
     * <p>页面工具可能死循环或抛出任意异常，因此调用恒带超时；异常归一为
     * {@code isError=true} 的结构化失败，页面返回的 {@code isError:true} 也保持失败语义。</p>
     */
    @Override
    public WebMcpCallResult callWebMcpTool(String frame, String name, Map<String, Object> input,
                                           long timeoutMillis) {
        try {
            return WebMcpAccess.call(currentPage(), frame, name, input, timeoutMillis);
        } catch (RuntimeException e) {
            return WebMcpCallResult.failed(WebMcpAccess.describe(e));
        }
    }

    /** 读取当前页（{@code page} 为 volatile，popup 切页后立即可见）。 */
    private Page currentPage() {
        return page;
    }

    /** 提取 aria snapshot 的纯文本行；保持顺序去重，最多 100 行（摘要交给 MCP 层按字节限流）。 */
    private static List<String> extractTextLines(String raw) {
        java.util.LinkedHashSet<String> lines = new java.util.LinkedHashSet<>();
        int start = 0;
        while (start < raw.length()) {
            int end = raw.indexOf('\n', start);
            if (end < 0) {
                end = raw.length();
            }
            int lineEnd = end > start && raw.charAt(end - 1) == '\r' ? end - 1 : end;
            String line = raw.substring(start, lineEnd);
            String trimmed = line.trim();
            if (trimmed.startsWith("- text:")) {
                String text = trimmed.substring("- text:".length()).trim();
                if (!text.isEmpty()) {
                    lines.add(text);
                }
                if (lines.size() >= 100) {
                    break;
                }
            }
            if (end == raw.length()) {
                break;
            }
            start = end + 1;
        }
        return List.copyOf(lines);
    }

    /**
     * 验证前静默窗口（D3 稳定语义，I-03）：等待页面稳定（导航感知 + 网络稳定）+ 静默窗口下限 + 超时预算兜底。
     * 总时长受 {@code budget} 约束（不无限等待）；不暴露 {@code evaluate}（R2 红线）；异常静默——
     * 已有「settle 后重新取快照」兜底（拿当前态）。实现核心为 Playwright 原语 {@code waitForLoadState}。
     */
    @Override
    public void settle(long windowMs) {
        long budget = Math.max(windowMs, 0L);
        if (budget <= 0L) {
            return; // 关闭：no-op，与现状一致
        }
        long deadlineNanos = FrameworkClock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget);
        try {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - FrameworkClock.nanoTime());
            if (remainingMs > 0L) {
                // 导航感知 + 网络稳定：等待 load state 收敛，超时受剩余预算约束（总时长有上限，不无限等待）
                page.waitForLoadState(LoadState.LOAD,
                        new Page.WaitForLoadStateOptions().setTimeout(remainingMs));
            }
        } catch (RuntimeException t) {
            LOGGER.debug("[settle] waitForLoadState interrupted (navigation in progress / network active / timeout), ignored: {}", t.toString());
        }
        // 静默窗口下限：补足到 budget（覆盖纯 JS 延迟渲染等无网络活动的稳定期）
        long stillNanos = deadlineNanos - FrameworkClock.nanoTime();
        if (stillNanos > 0L) {
            LockSupport.parkNanos(stillNanos);
        }
    }

    @Override
    public CommandResult execute(Command command) {
        // 并发所有权（P0 第 4 项）：同一 page 会话的命令经所有权契约独占串行执行，
        // 防止多 StepDriver / 多线程交错驱动同一通道导致 Playwright 并发异常。
        return ownership.runExclusive(() -> executeOnPage(command));
    }

    @Override
    public CommandResult fillSecret(LocatorSpec target, Supplier<char[]> secretSupplier) {
        return ownership.runExclusive(() -> {
            char[] secret = null;
            try {
                Locator locator = LocatorResolver.resolve(page, target, nls);
                if (!isPasswordInput(locator)) {
                    return CommandResult.fail("configured secret target must be an input[type=password]");
                }
                if (secretSupplier == null) {
                    return CommandResult.fail("configured secret supplier is not available");
                }
                secret = secretSupplier.get();
                if (secret == null || secret.length == 0) {
                    return CommandResult.fail("business SecretProvider returned no secret");
                }
                locator.fill(new String(secret), new Locator.FillOptions().setTimeout(timeoutFor(FILL)));
                return new CommandResult(true, null, null);
            } catch (RuntimeException e) {
                // Browser/Playwright diagnostics can include action details; never propagate them across this boundary.
                LOGGER.warn("[channel] secure password fill failed; details omitted");
                return CommandResult.fail("configured password fill failed; secret value omitted");
            } finally {
                if (secret != null) {
                    Arrays.fill(secret, '\0');
                }
            }
        });
    }

    private static boolean isPasswordInput(Locator locator) {
        Object tagName = locator.evaluate("el => el.tagName");
        return "INPUT".equalsIgnoreCase(String.valueOf(tagName))
                && "password".equalsIgnoreCase(locator.getAttribute("type"));
    }

    private CommandResult executeOnPage(Command command) {
        try {
            Command.ActionType action = command.action();
            Locator locator = command.target() == null ? null : toLocator(command.target());
            Map<String, String> params = command.params();
            switch (action) {
                case NAVIGATE:
                    page.navigate(params.get("url"),
                            new Page.NavigateOptions().setTimeout(timeoutFor(NAVIGATE)));
                    break;
                case CLICK:
                    require(locator, action).click(
                            new Locator.ClickOptions().setTimeout(timeoutFor(CLICK)));
                    break;
                case FILL:
                    Locator fillTarget = require(locator, action);
                    if (isPasswordInput(fillTarget)) {
                        return CommandResult.fail(
                                "password inputs require the business SecretProvider secure-fill tool");
                    }
                    fillTarget.fill(params.get("value"),
                            new Locator.FillOptions().setTimeout(timeoutFor(FILL)));
                    break;
                case SELECT:
                    require(locator, action).selectOption(params.get("option"),
                            new Locator.SelectOptionOptions().setTimeout(timeoutFor(SELECT)));
                    break;
                case CHECK:
                    require(locator, action).check(
                            new Locator.CheckOptions().setTimeout(timeoutFor(CHECK)));
                    break;
                case UNCHECK:
                    require(locator, action).uncheck(
                            new Locator.UncheckOptions().setTimeout(timeoutFor(UNCHECK)));
                    break;
                case WAIT:
                    if (locator != null) {
                        locator.waitFor(new Locator.WaitForOptions().setTimeout(timeoutFor(WAIT)));
                    } else {
                        page.waitForLoadState(LoadState.LOAD,
                                new Page.WaitForLoadStateOptions().setTimeout(timeoutFor(WAIT)));
                    }
                    break;
                case ASSERT_VISIBLE:
                    require(locator, action).waitFor(
                            new Locator.WaitForOptions().setTimeout(timeoutFor(ASSERT_VISIBLE)));
                    break;
                case ASSERT_TEXT:
                    require(locator, action);
                    String actual = locator.textContent();
                    String expected = params.get("text");
                    if (expected == null || !expected.equals((actual == null ? "" : actual.trim()))) {
                        return CommandResult.fail("ASSERT_TEXT mismatch: expected=[" + expected
                                + "] actual=[" + (actual == null ? "" : actual.trim()) + "]");
                    }
                    break;
                case SWITCH_TO_POPUP:
                    switchToPopup();
                    break;
                default:
                    return CommandResult.fail("Unsupported action: " + action);
            }
            return CommandResult.ok(snapshot());
        } catch (RuntimeException e) {
            return CommandResult.fail(e.getMessage());
        }
    }

    /**
     * 切换到最近弹出的新页面（P0 第 4 项 · Frame 生命周期）。
     *
     * <p>click 触发 {@code window.open} 后，新页面经 {@code onPopup} 捕获进 {@link #receivedPopups}；
     * 本方法把当前驱动目标切到该 popup（同一 context，资源随 {@link #close()} 一并释放）。
     * 若尚未捕获（回调异步），则以 {@link Command.ActionType#WAIT} 策略超时等待下一次 popup 事件兜底。</p>
     */
    private Page switchToPopup() {
        Page popup = awaitPopup();
        // pageId 的读取发生在 synchronized snapshot() 内；写入必须持同一把锁，
        // 否则 SpotBugs IS2_INCONSISTENT_SYNC 且并发下可见性无保证。
        // 只把赋值收进临界区，awaitPopup() 的等待不持锁，避免与 snapshot() 互等。
        synchronized (this) {
            this.page = popup;
            this.pageId = "page-" + Integer.toHexString(System.identityHashCode(popup));
        }
        // popup 由 window.open 异步加载，给一点 load 等待（失败不阻断切页）
        long loadTimeoutMs = timeoutFor(WAIT);
        try {
            popup.waitForLoadState(LoadState.LOAD,
                    new Page.WaitForLoadStateOptions().setTimeout(loadTimeoutMs));
        } catch (RuntimeException e) {
            // 切页已生效，后续命令会重新解析目标：不失败，但必须留下痕迹。
            LOGGER.warn("[channel] popup did not reach LOAD within {}ms; continuing with the new page: {}",
                    loadTimeoutMs, e.getMessage());
        }
        return popup;
    }

    /**
     * 等待 onPopup 回调捕获 popup（click 触发 window.open 后由 {@link #receivedPopups} 填充）。
     * Playwright 的 {@code onPopup} 通常在 click 返回前已派发，此处仅作异步边界兜底。
     */
    private Page awaitPopup() {
        long timeoutMs = timeoutFor(WAIT);
        long deadlineNanos = FrameworkClock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (receivedPopups.isEmpty()) {
            if (FrameworkClock.nanoTime() >= deadlineNanos) {
                throw new IllegalStateException("No popup captured within " + timeoutMs + "ms");
            }
            LockSupport.parkNanos(20_000_000L);
        }
        return receivedPopups.get(receivedPopups.size() - 1);
    }

    /**
     * 把 Role-First 定位符翻译为 Playwright Locator。
     *
     * <p>翻译只有一份实现（{@link LocatorResolver}）：命令通道与候选取证探针共用，
     * 保证"探测到的"与"将来执行到的"是同一条定位。</p>
     */
    private Locator toLocator(LocatorSpec spec) {
        return LocatorResolver.resolve(page, spec, nls);
    }

    /** 关闭底层页面/上下文/浏览器（幂等）。 */
    public void close() {
        CloseGuard.closeQuietly("broker-context", context);
        CloseGuard.closeQuietly("broker-browser", browser);
    }

    private static Locator require(Locator locator, Command.ActionType action) {
        if (locator == null) {
            throw new IllegalArgumentException("Action " + action + " requires a target");
        }
        return locator;
    }
}
