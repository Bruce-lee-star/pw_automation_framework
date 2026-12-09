package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.PageDiagnostics;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotBounds;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotEnvelope;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightSessionCloser;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.webmcp.WebMcpAccess;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.LoadState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command.ActionType.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
    /** 关闭幂等：release 可能被重复调用，第二次不得再碰已关闭的 Playwright 句柄。 */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /**
     * 捕获的 popup 新页面（P0 第 4 项 · Frame 生命周期）：click 触发 window.open 后由 onPopup 填充。
     *
     * <p>用阻塞队列而不是列表 + 轮询：等待方可被 timeout 与中断直接唤醒，不会在中断位置位后
     * 退化成“parkNanos 立即返回”的空转（{@code parkNanos} 在中断时立刻返回且不清标记）。</p>
     */
    private final BlockingQueue<Page> receivedPopups = new LinkedBlockingQueue<>();
    /**
     * 本次页面会话触发的下载。下载事件不保证与 click 同一线程到达，因此先用有界队列接住；
     * 真正落盘在 {@link #waitForDownload(long)} 中完成，避免事件回调里做磁盘 IO。
     */
    private final BlockingQueue<Download> receivedDownloads = new LinkedBlockingQueue<>();
    /** 原子下载已自己消费的事件；防止 onDownload 回调把它再次排到队列，下一轮 wait 拿到陈旧下载。 */
    private static final int CONSUMED_DOWNLOAD_HISTORY = 32;
    private final Object downloadCaptureLock = new Object();
    private final Deque<Download> consumedDownloads = new ArrayDeque<>();
    /**
     * “下一个对话框”的一次性策略：{@code null}=dismiss（默认），{@code true}=accept。
     * 对话框出现即消费，下一次调用要重新设置，避免一次 accept 永久生效。
     */
    private final AtomicReference<Boolean> nextDialogAccepts = new AtomicReference<>();
    /** 排障证据缓冲：只留最近若干条有界摘要，不进快照指纹、不写日志。 */
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();
    private final List<String> failedRequests = new CopyOnWriteArrayList<>();
    /** MCP 自己的诊断订阅策略；不复用业务 PageEventMonitor/PageInteractionMonitor。 */
    private final PlaywrightPageObservers pageObservers = new PlaywrightPageObservers();
    /** 单个诊断事件与缓冲条数的统一上界，避免页面刷屏把内存/上下文吃光。 */
    private static final int MAX_DIAGNOSTIC_EVENTS = 50;
    private static final int MAX_DIAGNOSTIC_CHARS = 300;
    /** settle 静默窗口的分段长度：每段都重新检查中断/预算，避免一整段 park 把取消拖到 5s。 */
    private static final long SETTLE_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    /** 视口截图超过该字节数就不回传，只给原因——避免一张图把工具结果撑爆。 */
    private static final int MAX_SCREENSHOT_BYTES = 2_000_000;
    /** 下载等待：默认 30s、硬上限 120s，避免调用方传一个无限等待把分发线程钉死。 */
    private static final long DEFAULT_DOWNLOAD_WAIT_MS = 30_000L;
    private static final long MAX_DOWNLOAD_WAIT_MS = 120_000L;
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
        page.onPopup(popup -> {
            registerPageHooks(popup);
            if (!receivedPopups.offer(popup)) {
                LOGGER.warn("[channel] popup capture queue rejected page; SWITCH_TO_POPUP may time out");
            }
        });
        registerPageHooks(page);
        pageObservers.attachTo(page, text -> safeDiagnostic(() -> remember(consoleErrors, text)));
        pageObservers.attachTo(context, text -> safeDiagnostic(() -> remember(failedRequests, text)));
    }

    /**
     * 每个实际承载文档的 Page 都要挂 dialog/download 监听：popup 是新 Page，不会继承初始
     * Page 的监听。只登记一次，且回调里不做磁盘 IO / 不读对话框正文。
     */
    private void registerPageHooks(Page target) {
        target.onDialog(dialog -> {
            boolean accept = Boolean.TRUE.equals(nextDialogAccepts.getAndSet(null));
            try {
                if (accept) {
                    dialog.accept();
                } else {
                    dialog.dismiss();
                }
            } catch (PlaywrightException e) {
                // 对话框可能已被页面自身关闭，或 context 正在关闭；只记录类型，不记录正文。
                LOGGER.warn("[channel] dialog {} failed: {}", accept ? "accept" : "dismiss",
                        e.getClass().getSimpleName());
            }
        });
        target.onDownload(download -> {
            synchronized (downloadCaptureLock) {
                if (isConsumedDownload(download)) {
                    return;
                }
                if (!receivedDownloads.offer(download)) {
                    LOGGER.warn("[channel] download capture queue rejected item;"
                            + " wait_for_download may time out");
                }
            }
        });
    }

    private boolean isConsumedDownload(Download download) {
        for (Download consumed : consumedDownloads) {
            if (consumed == download) {
                return true;
            }
        }
        return false;
    }

    /** 原子“点击 + 等待”已经拿到该下载，后续 onDownload 回调不能再把它当新事件入队。 */
    private void markDownloadConsumed(Download download) {
        synchronized (downloadCaptureLock) {
            consumedDownloads.removeIf(consumed -> consumed == download);
            while (consumedDownloads.size() >= CONSUMED_DOWNLOAD_HISTORY) {
                consumedDownloads.removeFirst();
            }
            consumedDownloads.addLast(download);
            receivedDownloads.remove(download);
        }
    }

    @Override
    public CommandResult setNextDialogPolicy(boolean acceptNext) {
        if (closed.get()) {
            return CommandResult.fail("browser session is closed");
        }
        nextDialogAccepts.set(acceptNext);
        return new CommandResult(true, null,
                acceptNext ? "next JavaScript dialog will be accepted"
                        : "next JavaScript dialog will be dismissed",
                null, Map.of("nextDialog", acceptNext ? "accept" : "dismiss"));
    }

    @Override
    public CommandResult waitForDownload(long timeoutMillis) {
        if (closed.get()) {
            return CommandResult.fail("browser session is closed");
        }
        long wait = boundedDownloadWait(timeoutMillis);
        Download download;
        try {
            download = receivedDownloads.poll(wait, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CommandResult.fail("interrupted while waiting for download");
        }
        if (download == null) {
            return CommandResult.fail("no download was triggered within " + wait + "ms");
        }
        return persistDownload(download);
    }

    @Override
    public CommandResult clickAndWaitDownload(LocatorSpec locator, long timeoutMillis) {
        if (closed.get()) {
            return CommandResult.fail("browser session is closed");
        }
        long wait = boundedDownloadWait(timeoutMillis);
        try {
            Download download = page.waitForDownload(
                    new Page.WaitForDownloadOptions().setTimeout((double) wait),
                    () -> toLocator(locator).click(
                            new Locator.ClickOptions().setTimeout((double) wait)));
            markDownloadConsumed(download);
            return persistDownload(download);
        } catch (PlaywrightException e) {
            return CommandResult.fail("download did not start within " + wait + "ms",
                    Map.of("failure", e.getClass().getSimpleName()));
        }
    }

    private static long boundedDownloadWait(long timeoutMillis) {
        return timeoutMillis > 0
                ? Math.min(timeoutMillis, MAX_DOWNLOAD_WAIT_MS) : DEFAULT_DOWNLOAD_WAIT_MS;
    }

    private CommandResult persistDownload(Download download) {
        String failure = download.failure();
        if (failure != null) {
            return CommandResult.fail("download failed", Map.of("failure", failure));
        }
        Path stored;
        try {
            Path dir = Paths.get("target", "mcp-downloads", contextId);
            Files.createDirectories(dir);
            String suggested = download.suggestedFilename();
            Path leaf = suggested == null || suggested.isBlank() ? null : Paths.get(suggested).getFileName();
            String safeName = leaf == null ? "download.bin"
                    : leaf.toString().replaceAll("[^A-Za-z0-9._-]", "_");
            stored = dir.resolve(FrameworkClock.currentTimeMillis() + "-" + safeName).normalize();
            if (!stored.startsWith(dir.normalize())) {
                return CommandResult.fail("download filename escaped the download directory");
            }
            download.saveAs(stored);
        } catch (IOException | PlaywrightException e) {
            return CommandResult.fail("download could not be saved",
                    Map.of("failure", e.getClass().getSimpleName()));
        }
        try {
            return new CommandResult(true, null, "download saved",
                    null, Map.of(
                            "suggestedFilename", String.valueOf(download.suggestedFilename()),
                            "path", stored.toString(),
                            "bytes", String.valueOf(Files.size(stored)),
                            "url", String.valueOf(download.url())));
        } catch (IOException e) {
            return CommandResult.fail("download saved but size could not be read",
                    Map.of("path", stored.toString(), "failure", e.getClass().getSimpleName()));
        }
    }

    /** 诊断是旁路证据：任何读取失败都不能中断页面事件（尤其 popup / 导航）。 */
    private static void safeDiagnostic(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
            //  file:// / about:blank 的响应对象不完整；丢弃这一条证据即可，异常内容不进日志。
            LOGGER.debug("[diagnostics] event capture failed; evidence dropped");
        }
    }

    /** 环形保留：满了淘汰最旧一条，而不是“到达上限后永久停止采集”。 */
    private static void remember(List<String> target, String raw) {
        String text = raw == null ? "" : raw;
        String bounded = text.length() <= MAX_DIAGNOSTIC_CHARS
                ? text : text.substring(0, MAX_DIAGNOSTIC_CHARS) + "…";
        if (target.size() >= MAX_DIAGNOSTIC_EVENTS) {
            target.remove(0);
        }
        target.add(bounded);
    }

    private long timeoutFor(Command.ActionType action) {
        return timeoutFor(action, Map.of());
    }

    /**
     * 运行期超时：命令显式携带 {@code timeoutMs} 时优先，否则取动作策略默认。
     *
     * <p>上限由 {@link ActionTypePolicy#MAX_TIMEOUT_MS} 兜底；非法值静默忽略而不是放宽成无限。
     * MCP 侧已在入参处拒绝越界值，这里再兜一层是因为同一通道也被 StepPlan 复用。</p>
     */
    private long timeoutFor(Command.ActionType action, Map<String, String> params) {
        String raw = params == null ? null : params.get("timeoutMs");
        if (raw != null && !raw.isBlank()) {
            try {
                long explicit = Long.parseLong(raw.trim());
                if (explicit > 0 && explicit <= ActionTypePolicy.MAX_TIMEOUT_MS) {
                    return explicit;
                }
            } catch (NumberFormatException ignored) {
                // 非法值不覆盖策略默认；留痕但不把原始输入写进日志。
                LOGGER.debug("[channel] invalid timeoutMs ignored");
            }
        }
        return timeoutResolver.timeoutMillis(action);
    }

    /** NAVIGATE 与 open_page 共用同一套 fail-closed 靶场校验，防止站内跳转逃逸到生产。 */
    @Override
    public void validateTarget(String url) {
        RouteTestBedHarness.rejectNonSandboxTarget(url);
    }

    /** 排障快照：默认只截可视区；列表条数由调用方给定并在这里再次收紧到统一上限。 */
    @Override
    public PageDiagnostics diagnostics(int maxConsoleErrors, int maxFailedRequests,
                                       boolean includeScreenshot, boolean fullPage) {
        int consoleLimit = Math.max(0, Math.min(maxConsoleErrors, MAX_DIAGNOSTIC_EVENTS));
        int requestLimit = Math.max(0, Math.min(maxFailedRequests, MAX_DIAGNOSTIC_EVENTS));
        String url;
        String title;
        try {
            url = page.url();
        } catch (RuntimeException e) {
            url = "<unknown>";
        }
        try {
            title = page.title();
        } catch (RuntimeException e) {
            title = "";
        }
        String screenshot = null;
        String reason = null;
        if (!includeScreenshot) {
            reason = "screenshot not requested";
        } else {
            try {
                byte[] bytes = page.screenshot(new Page.ScreenshotOptions().setFullPage(fullPage));
                if (bytes.length > MAX_SCREENSHOT_BYTES) {
                    reason = "screenshot exceeds " + MAX_SCREENSHOT_BYTES + " bytes; omitted";
                } else {
                    screenshot = Base64.getEncoder().encodeToString(bytes);
                }
            } catch (RuntimeException e) {
                reason = "screenshot unavailable: " + e.getClass().getSimpleName();
            }
        }
        List<String> console = tail(consoleErrors, consoleLimit);
        List<String> requests = tail(failedRequests, requestLimit);
        boolean truncated = consoleErrors.size() > console.size()
                || failedRequests.size() > requests.size()
                || screenshot == null && includeScreenshot;
        return new PageDiagnostics(url, title, screenshot, reason, console, requests, truncated);
    }

    private static List<String> tail(List<String> source, int limit) {
        if (limit <= 0 || source.isEmpty()) {
            return List.of();
        }
        int from = Math.max(0, source.size() - limit);
        return List.copyOf(source.subList(from, source.size()));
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
    Page currentPage() {
        return page;
    }

    @Override
    public String currentUrl() {
        try {
            return page.url();
        } catch (RuntimeException e) {
            //  页面已关闭：不把驱动异常冒充成"这里没有 URL"。
            return "";
        }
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
        // 静默窗口下限：补足到 budget（覆盖纯 JS 延迟渲染等无网络活动的稳定期）。
        //  分段等待：整段 park 会让“取消/收尾”多等最多 5s，也让中断标记被静默忽略。
        while (true) {
            long stillNanos = deadlineNanos - FrameworkClock.nanoTime();
            if (stillNanos <= 0L || Thread.currentThread().isInterrupted()) {
                return;
            }
            LockSupport.parkNanos(Math.min(stillNanos, SETTLE_SLICE_NANOS));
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

    /**
     * 命中数探针：即时计数，不触发自动等待。
     *
     * <p>与 {@link #snapshot()} 共用同一把所有权锁：计数与随后的动作必须看到同一个页面状态，
     * 否则"预检说唯一、动作说多个"这种自相矛盾的结论会让排查失去锚点。</p>
     */
    @Override
    public int count(LocatorSpec spec) {
        return ownership.runExclusive(() -> toLocator(spec).count());
    }

    /**
     * 命中元素摘要：{@code tag#id.class "前 40 字文本"}，最多 {@code limit} 条。
     *
     * <p>这里用一次受限的 {@code evaluate} 取"标签 + id + 前两个 class + 截断文本"，
     * 只回字符串，不回 DOM、不回 HTML：目的是让模型能在候选之间做选择，而不是把页面搬给它。
     * 元素来自已解析的 locator，不暴露给调用方做任意脚本。</p>
     */
    @Override
    public List<String> matches(LocatorSpec spec, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return ownership.runExclusive(() -> {
            Locator target = toLocator(spec);
            int hits = Math.min(target.count(), limit);
            java.util.ArrayList<String> out = new java.util.ArrayList<>(hits);
            for (int i = 0; i < hits; i++) {
                out.add(describeMatch(target.nth(i)));
            }
            return List.copyOf(out);
        });
    }

    /** 单个命中元素的摘要；取值失败不该让诊断本身变成异常，退化成序号即可。 */
    private static String describeMatch(Locator locator) {
        try {
            Object summary = locator.evaluate("el => {"
                    + "var tag = el.tagName ? el.tagName.toLowerCase() : '?';"
                    + "var id = el.id ? '#' + el.id : '';"
                    + "var cls = (typeof el.className === 'string' && el.className.trim())"
                    + " ? el.className.trim().split(' ').filter(function (c) { return c; })"
                    + "   .slice(0, 2).map(function (c) { return '.' + c; }).join('') : '';"
                    + "var text = (el.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 40);"
                    + "return tag + id + cls + (text ? ' \"' + text + '\"' : '');"
                    + "}");
            return summary == null ? "?" : String.valueOf(summary);
        } catch (RuntimeException e) {
            return "?";
        }
    }

    private CommandResult executeOnPage(Command command) {
        try {
            Command.ActionType action = command.action();
            Locator locator = command.target() == null ? null : toLocator(command.target());
            Map<String, String> params = command.params();
            switch (action) {
                case NAVIGATE:
                    String url = params.get("url");
                    // 与 open_page 同一条 fail-closed 护栏：站内跳转也不得逃逸靶场。
                    validateTarget(url);
                    page.navigate(url,
                            new Page.NavigateOptions().setTimeout(timeoutFor(NAVIGATE, params)));
                    break;
                case CLICK:
                    require(locator, action).click(
                            new Locator.ClickOptions().setTimeout(timeoutFor(CLICK, params)));
                    break;
                case FILL:
                    Locator fillTarget = require(locator, action);
                    if (isPasswordInput(fillTarget)) {
                        return CommandResult.fail(
                                "password inputs require the business SecretProvider secure-fill tool");
                    }
                    fillTarget.fill(params.get("value"),
                            new Locator.FillOptions().setTimeout(timeoutFor(FILL, params)));
                    break;
                case SELECT:
                    require(locator, action).selectOption(params.get("option"),
                            new Locator.SelectOptionOptions().setTimeout(timeoutFor(SELECT, params)));
                    break;
                case CHECK:
                    require(locator, action).check(
                            new Locator.CheckOptions().setTimeout(timeoutFor(CHECK, params)));
                    break;
                case UNCHECK:
                    require(locator, action).uncheck(
                            new Locator.UncheckOptions().setTimeout(timeoutFor(UNCHECK, params)));
                    break;
                case WAIT:
                    if (locator != null) {
                        locator.waitFor(new Locator.WaitForOptions().setTimeout(timeoutFor(WAIT, params)));
                    } else {
                        page.waitForLoadState(LoadState.LOAD,
                                new Page.WaitForLoadStateOptions().setTimeout(timeoutFor(WAIT, params)));
                    }
                    break;
                case ASSERT_VISIBLE:
                    require(locator, action).waitFor(
                            new Locator.WaitForOptions().setTimeout(timeoutFor(ASSERT_VISIBLE, params)));
                    break;
                case ASSERT_TEXT:
                    require(locator, action);
                    locator.waitFor(new Locator.WaitForOptions().setTimeout(timeoutFor(ASSERT_TEXT, params)));
                    String actual = locator.textContent();
                    String expected = params.get("text");
                    if (expected == null || !expected.equals((actual == null ? "" : actual.trim()))) {
                        String actualText = actual == null ? "" : actual.trim();
                        return CommandResult.fail("ASSERT_TEXT mismatch: expected=[" + expected
                                + "] actual=[" + actualText + "]",
                                Map.of("expected", expected == null ? "" : expected,
                                        "actual", actualText));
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
            consoleErrors.clear();
            failedRequests.clear();
        }
        pageObservers.attachTo(popup, text -> safeDiagnostic(() -> remember(consoleErrors, text)));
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
        Page popup;
        try {
            popup = receivedPopups.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a popup", e);
        }
        if (popup == null) {
            throw new IllegalStateException("No popup captured within " + timeoutMs + "ms");
        }
        //  一次点击可能连开多个窗口：取最新那个，避免切到更早的弹窗（旧实现取列表末元素但不清空）。
        Page newer;
        while ((newer = receivedPopups.poll()) != null) {
            popup = newer;
        }
        return popup;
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

    /**
     * 关闭底层上下文/浏览器（幂等）；不触发业务 closeContext 的 trace/video/outcome 收尾。
     *
     * <p>关闭动作在 {@link SessionOwnership} 内执行：调用方仍须保证 worker 已停止驱动，
     * 但即使 cleanup 线程提前到达，也只会等当前命令退出后才关，不会与在途命令并发。</p>
     */
    public void close() {
        ownership.runExclusive(() -> {
            if (!closed.compareAndSet(false, true)) {
                return null;
            }
            PlaywrightSessionCloser.close(context, browser);
            return null;
        });
    }

    private static Locator require(Locator locator, Command.ActionType action) {
        if (locator == null) {
            throw new IllegalArgumentException("Action " + action + " requires a target");
        }
        return locator;
    }
}
