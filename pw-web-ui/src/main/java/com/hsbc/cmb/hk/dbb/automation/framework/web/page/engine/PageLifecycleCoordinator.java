package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.TimeoutException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.codegen.spi.RoleCodegenBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.CloseGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.LoadState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;

/**
 * 页面生命周期编排子模块（T5-5 拆分，模块 5）。
 * <p>原 {@link BasePage} 的「页面切换 / 弹窗 / 下载 / 关闭」编排逻辑下沉至此。
 * <p>本类与 BasePage 同包（非 delegate 子包），以便直接调用其包级私有生命周期 seam
 * （{@code isPageClosed} / {@code onPageSwitched} / {@code setPageReference} /
 * {@code safeBringToFront} / {@code findLastAvailablePage}）；业务 Page 因处于不同包，
 * 编译期即无法访问这些 seam，杜绝误用。其余逻辑仅依赖 {@link BasePage} 公开 API
 * （{@code getContext} / {@code getPage} / {@code getPageRaw} / {@code ensureContextValid} 等），
 * 行为零回归；公开 API 不变（所有编排入口均为 additive 的静态委派）。
 * <p>本编排逻辑只切换/关闭 Page，<b>不关闭 Browser</b>（Browser 的关闭统一由 {@code cleanupAll()} 收口），
 * 避免误杀本线程的整个会话。
 */
public final class PageLifecycleCoordinator {

    // 路由回 BasePage 的日志类别，保证生产日志溯源与原实现一致（委派类跨包无法直访 BasePage.logger）。
    private static final Logger log = LoggerFactory.getLogger(BasePage.class);

    /** 哨兵值：不向 Playwright 传 timeout，沿用 BrowserContext 配置的默认超时。 */
    private static final long CONTEXT_DEFAULT_TIMEOUT_MS = -1L;

    private PageLifecycleCoordinator() {
        // 纯静态工具类，禁止实例化
    }

    /**
     * 入参校验：委派方法均为公开静态 API，必须防止业务方误传 null 而抛裸 NPE。
     * 抛 {@link IllegalArgumentException} 以给出语义化错误，便于生产溯源与快速定位。
     */
    private static void requireNonNullPage(BasePage bp) {
        if (bp == null) {
            throw new IllegalArgumentException(
                    "BasePage instance must not be null when performing lifecycle operations");
        }
    }

    /**
     * 按索引切换到指定页面（Page），负数表示从末尾倒数（-1 = 最后一个）。
     * 对标 Selenium {@code switchTo().window()}。内置 isClosed 守卫：负数索引若目标已关闭，
     * 自动向前回退到第一个未关闭的页面。
     *
     * @param bp    BasePage 实例
     * @param index 页面索引，支持负数（-1 = 最后一个，-2 = 倒数第二个…）
     */
    public static void switchToPage(BasePage bp, int index) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        List<Page> pages = bp.context.pages();
        if (pages.isEmpty())  {throw new TimeoutException("No pages available in context");} 

        int resolved = index >= 0 ? index : pages.size() + index;
        if (resolved < 0 || resolved >= pages.size())
             {throw new IndexOutOfBoundsException("Invalid page index: " + index);} 

        Page target = pages.get(resolved);

        // 负数索引场景：目标可能已关闭，从该位置向前回退
        if (index < 0 && bp.isPageClosed(target)) {
            target = bp.findLastAvailablePage(pages, resolved);
        }
        if (bp.isPageClosed(target))
             {throw new TimeoutException("Target page at index " + index + " is closed");} 

        bp.setPageReference(target);
        bp.safeBringToFront();
        bp.onPageSwitched();
        logPageSwitchInfo(bp);
    }

    /**
     * 切换到指定的 Page 实例（用于 waitForPopup 等 Playwright API 捕获到的外部 Page）。
     * 与 {@link #waitForNewPage(BasePage, Runnable, int)} 不同，本方法跳过事件监听，
     * 直接使用调用方已捕获的 Page 引用。
     *
     * @param bp   BasePage 实例
     * @param page 目标页面（Page 实例，不能为 null 或已关闭）
     * @return 切换后的 Page
     */
    public static Page switchToPage(BasePage bp, Page page) {
        requireNonNullPage(bp);
        if (page == null) {
            throw new IllegalArgumentException("page must not be null");
        }
        if (page.isClosed()) {
            throw new TimeoutException("Target page is already closed");
        }
        bp.ensureContextValid();
        bp.setPageReference(page);
        bp.safeBringToFront();
        bp.onPageSwitched();
        logPageSwitchInfo(bp);
        return page;
    }

    /**
     * 触发操作并等待新页面打开，对标 Selenium {@code switchTo().newWindow()}。
     * 基于 Playwright 原生 {@code context.waitForPage(action)} 在浏览器事件级捕获新 Tab。
     *
     * @param bp          BasePage 实例
     * @param trigger     触发新页面打开的操作（如点击链接）
     * @param timeoutSecs 等待超时秒数
     * @return 新打开的 Page 实例
     */
    public static Page waitForNewPage(BasePage bp, Runnable trigger, int timeoutSecs) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        try {
            return awaitAndAcceptNewPage(bp, trigger, timeoutMs(timeoutSecs));
        } catch (PlaywrightException e) {
            throw new TimeoutException("Waiting for new page timed out after " + timeoutSecs + " seconds", e);
        }
    }

    /**
     * 仅等待新页面（不触发操作），适用场景：前序步骤已触发新 Tab，本方法负责等待+切换。
     * 先检查是否已有新页面（快速路径），若无则通过 {@code context.waitForPage()} 注册事件监听。
     *
     * @param bp          BasePage 实例
     * @param timeoutSecs 等待超时秒数
     * @return 新打开的 Page 实例
     */
    public static Page waitForNewPage(BasePage bp, int timeoutSecs) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        long budgetMs = timeoutMs(timeoutSecs);
        // 快速路径：前序步骤可能已触发新页面，直接检查是否已存在
        for (int i = bp.context.pages().size() - 1; i >= 0; i--) {
            Page p = bp.context.pages().get(i);
            if (p != bp.getPageRaw() && !bp.isPageClosed(p)) {
                return acceptNewPage(bp, p, budgetMs);
            }
        }
        // 慢路径：注册 Playwright 原生 page 事件监听
        try {
            return awaitAndAcceptNewPage(bp, () -> {}, budgetMs);
        } catch (PlaywrightException e) {
            throw new TimeoutException("Waiting for new page timed out after " + timeoutSecs + " seconds", e);
        }
    }

    /**
     * 触发操作并等待新页面打开（<b>不指定超时</b>）：沿用 Playwright 上下文默认超时
     * （由框架配置驱动，如 {@code playwright.context.*}），避免在拾取生成物里硬编码秒数——
     * 硬编码会让慢环境（CI / 跨区域网络）在固定秒数处误报 TimeoutException。
     *
     * @param bp      BasePage 实例
     * @param trigger 触发新页面打开的操作（如点击链接）
     * @return 新打开的 Page 实例
     */
    public static Page waitForNewPage(BasePage bp, Runnable trigger) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        try {
            return awaitAndAcceptNewPage(bp, trigger, CONTEXT_DEFAULT_TIMEOUT_MS);
        } catch (PlaywrightException e) {
            throw new TimeoutException("Waiting for new page timed out (context default timeout)", e);
        }
    }

    /**
     * 等待下载：在 {@code trigger} 触发的一次下载完成前阻塞。
     * <p>
     * 框架在创建 {@code BrowserContext} 时已设置 {@code acceptDownloads(true)}，使 Playwright 能够捕获下载
     * 事件并返回 {@link Download} 对象。<b>框架不自动保存下载文件</b>——{@code playwright.browser.downloadsPath}
     * 仅是业务 {@code saveAs} 的<b>推荐根目录</b>，并非 Playwright 的 context 级自动落盘点。
     * 因此返回的 {@link Download#path()} 指向 Playwright 内部<b>临时目录</b>，context 关闭 / 被 GC 后即被回收；
     * 若需稳定文件，必须自行 {@code download.saveAs(path)}，或直接改用
     * {@link #waitForDownloadSaved(BasePage, Runnable, int)}（一次返回已落盘的路径/文件名/目录）。
     *
     * @param bp          BasePage 实例
     * @param trigger     触发下载的操作（如点击下载链接）
     * @param timeoutSecs 等待超时秒数
     * @return 本次下载的 {@link Download}（可读 {@code suggestedFilename()} / {@code url()}，
     *         但 {@code path()} 为临时路径，需再 {@code saveAs(path)} 才能持久）。
     */
    public static Download waitForDownload(BasePage bp, Runnable trigger, int timeoutSecs) {
        requireNonNullPage(bp);
        Page page = bp.getPage();
        try {
            return page.waitForDownload(new Page.WaitForDownloadOptions().setTimeout((long) timeoutSecs * 1000),
                    () -> trigger.run());
        } catch (PlaywrightException e) {
            throw new TimeoutException("Waiting for download timed out after " + timeoutSecs + " seconds", e);
        }
    }

    /**
     * 等待下载（<b>不指定超时</b>）：沿用 Playwright 上下文默认超时，与
     * {@link #waitForNewPage(BasePage, Runnable)} 同口径。
     *
     * <p>本重载同时是拾取生成物里 {@code xxx.waitForDownload(() -> ...)}（单参）的落地入口——
     * 此前生成器只输出单参调用而框架仅有双参重载，生成代码无法编译。</p>
     *
     * @param bp      BasePage 实例
     * @param trigger 触发下载的操作（如点击下载链接）
     * @return 本次下载的 {@link Download}（可读 {@code suggestedFilename()} / {@code url()}，
     *         并调用 {@code saveAs(path)} 自行落盘）。
     */
    public static Download waitForDownload(BasePage bp, Runnable trigger) {
        requireNonNullPage(bp);
        Page page = bp.getPage();
        try {
            return page.waitForDownload(new Page.WaitForDownloadOptions(), () -> trigger.run());
        } catch (PlaywrightException e) {
            throw new TimeoutException("Waiting for download timed out (context default timeout)", e);
        }
    }

    /**
     * 等待下载并<b>自动落盘</b>（沿用框架默认线程隔离目录）。
     * <p>
     * 底层复用 {@link #waitForDownload(BasePage, Runnable, int)} 捕获 {@link Download}，再调用
     * {@code saveAs} 把文件落到 {@link PlaywrightManager#downloadDirectoryForCurrentThread()}
     * （{@code <playwright.browser.downloadsPath>/thread-<线程序号>}），一次返回
     * {@link DownloadInfo}（稳定路径 / 文件名 / 目录）。用例结束由框架自动清理本线程子目录。
     * <p>
     * 相比直接 {@link #waitForDownload} 再手动 {@code saveAs}，本方法消除「不调用 saveAs 时
     * {@code Download.path()} 是临时文件、context 关闭后被回收」的歧义，是企业级推荐入口。
     *
     * @param bp          BasePage 实例
     * @param trigger     触发下载的操作（如点击下载链接）
     * @param timeoutSecs 等待超时秒数
     * @return 本次下载的 {@link DownloadInfo}（{@code path()} 已稳定落盘，可直接读取 / 挂报告证据）
     */
    public static DownloadInfo waitForDownloadSaved(BasePage bp, Runnable trigger, int timeoutSecs) {
        DownloadInfo info = waitForDownloadSaved(bp, trigger, timeoutSecs,
                PlaywrightManager.downloadDirectoryForCurrentThread());
        attachToReportIfEnabled(info);
        return info;
    }

    /**
     * 同 {@link #waitForDownloadSaved(BasePage, Runnable, int)}，沿用 Playwright 上下文默认超时。
     *
     * @param bp      BasePage 实例
     * @param trigger 触发下载的操作（如点击下载链接）
     * @return 本次下载的 {@link DownloadInfo}
     */
    public static DownloadInfo waitForDownloadSaved(BasePage bp, Runnable trigger) {
        DownloadInfo info = waitForDownloadSaved(bp, trigger, PlaywrightManager.downloadDirectoryForCurrentThread());
        attachToReportIfEnabled(info);
        return info;
    }

    /**
     * 按开关 {@code playwright.browser.download.attachToReport.enabled}（默认 false）自动把下载文件挂到报告。
     *
     * <p>只作用于<b>框架线程隔离目录</b>的两个公开重载（业务推荐入口）；显式 {@code saveDir} 重载与
     * 包级 {@link #saveDownloadTo} 不自动挂载（保留给单测/特殊落盘）。开关读取失败时降级为「不挂载」，
     * 绝不影响下载本身的结果。</p>
     */
    private static void attachToReportIfEnabled(DownloadInfo info) {
        if (info == null) {
            return;
        }
        try {
            if (Boolean.TRUE.equals(FrameworkConfigManager.getBoolean(
                    WebFrameworkConfig.PLAYWRIGHT_BROWSER_DOWNLOAD_ATTACH_TO_REPORT_ENABLED))) {
                info.attachToReport();
            }
        } catch (Exception | LinkageError e) {
            log.warn("[download] attachToReport switch unavailable, skipping auto-attach: {}", e.toString());
        }
    }

    /**
     * 等待下载并自动落盘到<b>指定目录</b>（不依赖框架线程隔离目录，便于单测与特殊落盘需求）。
     *
     * @param bp          BasePage 实例
     * @param trigger     触发下载的操作（如点击下载链接）
     * @param timeoutSecs 等待超时秒数
     * @param saveDir     落盘根目录（方法内以 {@code suggestedFilename()} 拼出最终文件）
     * @return 本次下载的 {@link DownloadInfo}
     */
    public static DownloadInfo waitForDownloadSaved(BasePage bp, Runnable trigger, int timeoutSecs, Path saveDir) {
        Download dl = waitForDownload(bp, trigger, timeoutSecs);
        return saveDownloadTo(dl, saveDir);
    }

    /**
     * 同 {@link #waitForDownloadSaved(BasePage, Runnable, int, Path)}，沿用 context 默认超时。
     */
    public static DownloadInfo waitForDownloadSaved(BasePage bp, Runnable trigger, Path saveDir) {
        Download dl = waitForDownload(bp, trigger);
        return saveDownloadTo(dl, saveDir);
    }

    /**
     * 把下载文件落到 {@code saveDir/suggestedFilename}，返回 {@link DownloadInfo}。
     * 包级私有：被上述重载共用，亦便于单测直接覆盖。
     */
    static DownloadInfo saveDownloadTo(Download dl, Path saveDir) {
        String filename = dl.suggestedFilename();
        Path file = saveDir.resolve(filename);
        dl.saveAs(file);
        return new DownloadInfo(saveDir, file, filename, dl.url());
    }

    /**
     * 关闭当前页面并自动切换到前一个页面。
     * 若当前已是最前页面则切换到 index 0；不会关闭唯一页面。
     *
     * @param bp BasePage 实例
     */
    public static void closeCurrentPage(BasePage bp) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        List<Page> pages = bp.context.pages();

        if (pages.isEmpty()) {
            log.warn("No pages available in context");
            bp.page = null;
            return;
        }

        if (pages.size() <= 1) {
            log.warn("Only one page available (size={}), skipping close to avoid losing the last page", pages.size());
            Page onlyPage = pages.get(0);
            if (bp.page != onlyPage) {
                bp.setPageReference(onlyPage);
                bp.onPageSwitched();
            }
            return;
        }

        int currentIndex = pages.indexOf(bp.page);
        try {
            if (bp.page != null && !bp.page.isClosed()) {
                // 标记本页为"框架主动关闭"：onClose 据此不再补登记 closeCurrentPage 步骤
                // （代码已显式调用 closeCurrentPage，重复登记会导致回放重复关闭）。
                // 经 codegen 桥接（未注册=no-op，等价于默认关闭，零回归）。
                RoleCodegenBridgeRegistry.getBridge().ifPresent(b -> {
                    if (b.isCodegenEnabled()) {
                        b.markFrameworkClose(bp.page);
                    }
                });
                //  PageImpl.close() 无 timeout：未决导航 / beforeunload 对话框会无限等，
                //  与 context / browser 关闭同口径由看门狗设限；超时后下方照常刷新 page 引用。
                CloseGuard.runBounded("page-close:current", bp.page::close, CloseGuard.PAGE_CLOSE_LIMIT_MS);
            } else {
                log.debug("Current page reference is null or already closed, skip close()");
            }
        } catch (Exception e) {
            log.warn("Exception while closing current page: {}", e.getMessage());
        }

        List<Page> updatedPages = bp.context.pages();
        if (updatedPages.isEmpty()) {
            log.warn("No pages available after closing current page, page reference will be null");
            bp.page = null;
            return;
        }
        int targetIndex = Math.max(0, Math.min(currentIndex, updatedPages.size()) - 1);
        bp.setPageReference(updatedPages.get(targetIndex));
        bp.onPageSwitched();
    }

    /**
     * 关闭除当前页面之外的所有其他页面，保持当前页面为 context 内唯一页面。
     * 若仅剩 1 个页面或 context 为空则不执行任何关闭操作。
     *
     * @param bp BasePage 实例
     */
    public static void closeOtherPages(BasePage bp) {
        requireNonNullPage(bp);
        bp.ensureContextValid();
        List<Page> pages = bp.context.pages();
        if (pages.size() <= 1) {
            log.debug("closeOtherPages skipped: page count={}, nothing to close", pages.size());
            return;
        }

        for (Page p : pages) {
            if (p == bp.page)  {continue;} 
            try {
                if (!p.isClosed()) {
                    // 标记为"框架主动关闭"，onClose 不再补登记 closeCurrentPage 步骤。
                    // 经 codegen 桥接（未注册=no-op，等价于默认关闭，零回归）。
                    RoleCodegenBridgeRegistry.getBridge().ifPresent(b -> {
                        if (b.isCodegenEnabled()) {
                            b.markFrameworkClose(p);
                        }
                    });
                    p.close();
                }
            } catch (Exception e) {
                log.warn("Exception while closing other page: {}", e.getMessage());
            }
        }
        log.debug("closeOtherPages done: closed {} other pages, current page retained",
                pages.size() - 1);
    }

    /** 新页面校验 + 等待加载 + 切换 + 日志，供三个重载共用；timeoutMs <= 0 表示 context 默认超时。 */
    private static Page acceptNewPage(BasePage bp, Page newPage, long timeoutMs) {
        try {
            if (newPage.isClosed()) {
                throw new TimeoutException("New page was created but already closed");
            }
        } catch (Exception e) {
            if (e instanceof TimeoutException)  {throw (TimeoutException) e;} 
            log.warn("isClosed() check failed, page may already be gone: {}", e.getMessage());
            throw new TimeoutException("New page is no longer available (closed/destroyed)");
        }
        waitForNewPageLoaded(newPage, timeoutMs);
        bp.setPageReference(newPage);
        bp.safeBringToFront();
        bp.onPageSwitched();
        logPageSwitchInfo(bp);
        return newPage;
    }

    /** 显式秒数 → 毫秒；0/负数回落哨兵值，避免 Playwright 中 timeout=0 表示永不超时。 */
    private static long timeoutMs(int timeoutSecs) {
        return timeoutSecs > 0 ? (long) timeoutSecs * 1000 : CONTEXT_DEFAULT_TIMEOUT_MS;
    }

    /**
     * 等 page 事件与等加载共享同一份预算：用剩余预算等 LOAD，整个调用最坏耗时仍是 1×timeoutSecs。
     * context 默认超时（哨兵值）时原样透传，不额外设置 Playwright timeout。
     */
    private static Page awaitAndAcceptNewPage(BasePage bp, Runnable trigger, long timeoutMs) {
        long startNanos = FrameworkClock.nanoTime();
        Page newPage = awaitPageEvent(bp.context, trigger, timeoutMs);
        long remainingMs = timeoutMs <= 0
                ? timeoutMs
                : Math.max(timeoutMs - (FrameworkClock.nanoTime() - startNanos) / 1_000_000L, 1L);
        return acceptNewPage(bp, newPage, remainingMs);
    }

    /** 把显式超时真正下传给 Playwright（原实现只在异常文案里写了 timeoutSecs）。 */
    private static Page awaitPageEvent(BrowserContext context, Runnable trigger, long timeoutMs) {
        BrowserContext.WaitForPageOptions options = new BrowserContext.WaitForPageOptions();
        if (timeoutMs > 0) {
            options.setTimeout(timeoutMs);
        }
        return context.waitForPage(options, trigger);
    }

    /**
     * {@code waitForPage} 在 page 事件触发时即返回，新页可能仍停在 about:blank / 加载中。
     * 返回前统一等到 LOAD；加载超时沿用弹窗口径——不阻断切页，仅留日志。
     */
    private static void waitForNewPageLoaded(Page newPage, long timeoutMs) {
        try {
            Page.WaitForLoadStateOptions options = new Page.WaitForLoadStateOptions();
            if (timeoutMs > 0) {
                options.setTimeout(timeoutMs);
            }
            newPage.waitForLoadState(LoadState.LOAD, options);
        } catch (RuntimeException e) {
            log.warn("New page did not reach LOAD within {}ms; continuing: {}", timeoutMs, e.getMessage());
        }
    }

    /** 安全记录页面切换日志（url/title 可能在 page 已关闭时抛异常）。 */
    private static void logPageSwitchInfo(BasePage bp) {
        try {
            log.info("Switch to page: url={}, title={}", bp.getPageRaw().url(), bp.getPageRaw().title());
        } catch (Exception e) {
            log.warn("Unable to log new page info (url/title): {}", e.getMessage());
        }
    }
}
