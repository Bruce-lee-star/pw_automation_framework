package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementNotFoundException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bridge.MonitorAssertionCheckpoint;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.event.PageInteractionMonitor;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.LoadState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * 元素操作的「执行模板 + 重试 + 诊断 + 错误构建」横切支撑（包级私有）。
 *
 * <p>从 {@link PageElement} 下沉：元素动作 / 取值类方法只描述「做什么」，
 * 而异常翻译、Playwright 等待失败诊断、失败截图、详细错误信息构建等
 * 企业级错误处理横切逻辑统一收口于此，使 {@link PageElement} 退化为
 * 「能力门面 + 薄委托」，公开 API 零变更。
 *
 * <p>日志路由回 {@link PageElement} 的 logger（同名），保持生产溯源一致；
 * 全部为静态方法、不持有任何实例状态，线程安全。
 */
final class ElementOperationSupport {

    private static final Logger logger = LoggerFactory.getLogger(PageElement.class);

    private ElementOperationSupport() {
    }

    // ==================== Safe Execution Template ====================
    /**
     * 安全的 Locator 操作执行模板——统一处理 Playwright 异常转换 + 自动诊断收集。
     * 失败时自动收集 DOM 诊断信息并捕获截图（经 {@link #captureDiagnosticsAndLog}）。
     */
    static <T> T executeSafely(Supplier<Locator> locatorFn, String selector,
                               BasePage page, Supplier<T> action, String operation) {
        awaitFrameQuiet(page, operation);
        // MONITOR 断言安全点：等待期间入队的响应轮询在此 drain 并结算，失败立即抛错，
        // 不让元素取值/状态查询把断言拖到步骤或场景末尾。
        MonitorAssertionCheckpoint.checkNow();
        try {
            return action.get();
        } catch (TimeoutError e) {
            ElementNotFoundException ex = new ElementNotFoundException(selector, e);
            captureDiagnosticsAndLog(locatorFn, selector, page, operation, ex);
            throw ex;
        } catch (PlaywrightException e) {
            recordStrictViolation(e, selector, operation);
            if (isNavigationOrContextLoss(e)) {
                // 检测到路由/导航变化：等 DOM 加载完毕（仅一次），再操作一次，吸收导航抖动
                waitForDomSettled(page, operation, selector);
                try {
                    return action.get();
                } catch (RuntimeException e2) {
                    //  P1-8：与 executeWithRetry 对齐 —— 等 DOM 落定后仍失败（含非 Playwright 异常，如框架 NPE）
                    //  也收集 DOM 诊断并包装为 ElementOperationException，不再直接逃逸。
                    recordStrictViolation(e2, selector, operation);
                    ElementOperationException ex = new ElementOperationException(operation, selector,
                        "Failed: " + operation, e2);
                    captureDiagnosticsAndLog(locatorFn, selector, page, operation, ex);
                    throw ex;
                }
            }
            ElementOperationException ex = new ElementOperationException(operation, selector,
                "Failed: " + operation, e);
            captureDiagnosticsAndLog(locatorFn, selector, page, operation, ex);
            throw ex;
        }
    }

    /**
     * 定位健康度证据：只记 Playwright strict 违例（一次定位命中多个元素），不改执行语义。
     *
     * <p>放在异常路径而非每次操作前，是为了零额外 DOM 成本——strict 是否发生由 Playwright 自己判定。</p>
     */
    private static void recordStrictViolation(Throwable error, String selector, String operation) {
        LocatorHealthRecorder.recordFailure(error, selector, operation);
    }

    /**
     * 失败时自动收集诊断信息 + 截图（executeSafely 的失败路径）。
     * 这里只收集基础诊断信息用于快速定位问题，不做完整的 DOM 上下文分析。
     */
    private static void captureDiagnosticsAndLog(Supplier<Locator> locatorFn, String selector,
                                                 BasePage page, String operation, RuntimeException ex) {
        try {
            ElementDiagnosticsCollector diagnostics = new ElementDiagnosticsCollector(
                    locatorFn.get(), selector, page.getPageRaw(), page.getCurrentFrame());
            ElementOperationException.DiagnosticInfo info = diagnostics.collect();
            logger.debug("[{}] failed on '{}' | exists={} visible={} enabled={} count={}",
                operation, selector,
                info.existsInDom(), info.isVisible(), info.isEnabled(), info.elementCount());
        } catch (Exception e) {
            // 诊断收集本身不应影响主异常抛出（预期降级，但不得静默，D7-3）
            logger.debug("[ElementOperationSupport] diagnostics collection failed: {}", e.toString());
        }
    }

    // ==================== Retry Core (Enterprise-grade) ====================
    /**
     * 带成功检查的重试机制（无 testName 重载）。
     *
     * <p>Playwright 的动作类 API（click / fill / check / hover / dispatchEvent 等）已内置
     * actionability 自动等待（attached→visible→stable→enabled→receives events），
     * 并在其超时窗口内持续探测；框架再做「sleep + 轮询」式重试会与 Playwright 原生等待叠加，
     * 引入额外延迟与抖动，违背 Playwright 的设计哲学。故此处仅单次执行动作，失败即收集诊断并抛出。
     */
    static void executeWithRetry(Supplier<Locator> locatorFn, String selector,
                                 BasePage page, Supplier<Boolean> action, String operation) {
        executeWithRetry(locatorFn, selector, page, action, operation, null);
    }

    static void executeWithRetry(Supplier<Locator> locatorFn, String selector,
                                 BasePage page, Supplier<Boolean> action,
                                 String operation, String testName) {
        awaitFrameQuiet(page, operation);
        // MONITOR 断言安全点：所有 click/fill/check/... 动作前统一检查（见 executeSafely 注释）。
        MonitorAssertionCheckpoint.checkNow();

        Boolean first;
        try {
            first = action.get();
        } catch (PlaywrightException e) {
            handleNavRetry(locatorFn, selector, page, action, operation, testName, e);
            return; // handleNavRetry 内部：导航重试成功即 return；仍失败已抛诊断异常
        } catch (RuntimeException e) {
            // 非 Playwright 异常（如框架自身 NPE）不重试，按原语义包装抛出（P1-8 对齐 executeSafely 首 catch）
            throw buildRetryException(locatorFn, selector, page, operation, testName, e);
        }
        if (first != null && first) {
            return; // 成功（honors Supplier<Boolean> 契约）
        }
        //  P1-8：action 返回 false / null 而未抛异常 = 逻辑失败，此前被静默吞掉（false 与 true 等价）。
        //  现按失败收口（含 DOM 诊断 + 截图），使 Supplier<Boolean> 契约真正成立。
        throw buildRetryException(locatorFn, selector, page, operation, testName,
                new ElementOperationException(operation, selector,
                        "Action returned false (logical failure, no exception)", null));
    }

    /**
     * 导航/上下文丢失分支：等 DOM 落定后重试一次。成功即返回；仍失败（抛 PlaywrightException 或返回 false）
     * 则抛带 DOM 诊断的 {@link ElementOperationException}。非 Playwright 异常同样包诊断（P1-8 对齐）。
     */
    private static void handleNavRetry(Supplier<Locator> locatorFn, String selector, BasePage page,
                                       Supplier<Boolean> action, String operation, String testName,
                                       PlaywrightException e) {
        if (!isNavigationOrContextLoss(e)) {
            throw buildRetryException(locatorFn, selector, page, operation, testName, e);
        }
        // 检测到路由/导航变化：等 DOM 加载完毕（仅一次），再操作一次
        waitForDomSettled(page, operation, selector);
        try {
            Boolean r2 = action.get();
            if (r2 != null && r2) {
                return; // 重试成功
            }
            // 重试后仍逻辑失败（返回 false / null）
            throw buildRetryException(locatorFn, selector, page, operation, testName,
                    new ElementOperationException(operation, selector,
                            "Action returned false after nav settle (logical failure)", null), 1);
        } catch (PlaywrightException e2) {
            throw buildRetryException(locatorFn, selector, page, operation, testName, e2, 1);
        } catch (RuntimeException e2) {
            // 非 Playwright（P1-8 对齐：重试失败也包诊断，与 executeWithRetry 首 catch 一致）
            throw buildRetryException(locatorFn, selector, page, operation, testName, e2, 1);
        }
    }

    /** 构造与原 executeWithRetry 失败路径一致的「诊断异常」（含 DOM 诊断 + 截图 + 详细错误信息）。 */
    private static RuntimeException buildRetryException(Supplier<Locator> locatorFn, String selector,
            BasePage page, String operation, String testName, RuntimeException lastEx) {
        return buildRetryException(locatorFn, selector, page, operation, testName, lastEx, 0);
    }

    private static RuntimeException buildRetryException(Supplier<Locator> locatorFn, String selector,
            BasePage page, String operation, String testName, RuntimeException lastEx, int retryCount) {
        // 定位健康度证据：统一在「最终判定失败」处留证（首轮失败与导航后重试失败都汇于此）。
        recordStrictViolation(lastEx, selector, operation);
        ElementDiagnosticsCollector diagnostics = new ElementDiagnosticsCollector(
                locatorFn.get(), selector, page.getPageRaw(), page.getCurrentFrame());
        ElementOperationException.DiagnosticInfo info = diagnostics.collect();
        info.retryCount(retryCount);

        String elementState = determineElementState(info);
        String customMessage = buildDetailedErrorMessage(operation, lastEx, diagnostics,
                retryCount, elementState, selector);

        ElementOperationException ex = ElementOperationException.builder()
            .selector(selector)
            .operation(operation)
            .pageUrl(diagnostics.getPageUrl())
            .elementState(elementState)
            .diagnosticInfo(info)
            .cause(lastEx)
            .customMessage(customMessage)
            .build();

        captureFailureAndLog(operation, testName, ex, diagnostics);
        return ex;
    }

    private static String determineElementState(ElementOperationException.DiagnosticInfo diag) {
        if (!diag.existsInDom())  {return "NOT_FOUND_IN_DOM";} 
        if (!diag.isVisible())  {return "NOT_VISIBLE";} 
        if (!diag.isEnabled())  {return "NOT_ENABLED";} 
        if (!diag.isEditable())  {return "NOT_EDITABLE";} 
        return "INTERACTABLE_BUT_FAILED";
    }

    /**
     * 判断异常是否由导航/执行上下文销毁引起（可重试），兼容 firefox/chromium 提示文案。
     * 与 {@link PageElement} 中的判定同源：路由规范化（en-US↔en-us）/重定向/SPA 软导航会销毁重建 DOM，
     * 此期间的元素操作会立即抛 PlaywrightException（非 TimeoutError），需等 DOM 落定后重试。
     */
    private static boolean isNavigationOrContextLoss(PlaywrightException e) {
        String m = e.getMessage();
        if (m == null) {
            return false;
        }
        m = m.toLowerCase();
        return m.contains("execution context") || m.contains("context was destroyed")
                || m.contains("object doesn't exist") || m.contains("does not exist")
                || m.contains("navigation") || m.contains("navigating")
                || m.contains("frame detached") || m.contains("frame was detached");
    }

    /**
     * 抖动闸门（<b>先落定，再操作元素</b>）：主框架导航后先等页面静默（有界），再发起元素操作。
     *
     * <p><b>为什么必须在"操作之前"</b>：导航抖动窗口内发起操作时，驱动可能推来引用<b>已回收 frame</b> 的
     * 事件（{@code Object doesn't exist: frame@…}），该异常会<b>中断</b>正在等待的那次调用 —— 失败后重试
     * 只能补救，事前落定才能避免（2026-10-10 实测：登录后 en-US↔en-us 抖动期点击直接失败）。</p>
     *
     * <p>零成本路径：无近期导航时仅一次弱引用查表 + 一次 {@code nanoTime} 比较；等待上界见
     * {@link PageInteractionMonitor#awaitQuiet(com.microsoft.playwright.Page)}。</p>
     */
    private static void awaitFrameQuiet(BasePage page, String operation) {
        Page pw = page.getPageRaw();
        if (pw == null) {
            return;
        }
        long waitedMs = PageInteractionMonitor.awaitQuiet(pw);
        if (waitedMs > 0) {
            logger.debug("[churn] waited {}ms for the page to settle before '{}'", waitedMs, operation);
        }
    }

    /**
     * 等待页面加载完毕（DOMContentLoaded，吸收路由/导航变化），再让上层重试元素操作。
     *
     * <p>超时取 {@code playwright.page.timeout}（该键的语义 = <b>页面加载超时</b>）；原实现硬编码 10s，
     * 与该键语义脱节（2026-10-10 修正接线）。导航仍在进行时 {@code waitForLoadState} 可能本身被中断
     * ——忽略该异常，交由上层继续探测。</p>
     */
    private static void waitForDomSettled(BasePage page, String operation, String selector) {
        try {
            Page pw = page.getPageRaw();
            if (pw != null) {
                pw.waitForLoadState(LoadState.DOMCONTENTLOADED,
                        new Page.WaitForLoadStateOptions().setTimeout(page.getConfig().getPageTimeout()));
                logger.debug("[ElementOperationSupport] nav/route change detected on '{}' ({}); "
                        + "waited for DOMContentLoaded before retry", selector, operation);
            }
        } catch (PlaywrightException e) {
            logger.debug("[ElementOperationSupport] waitForDomSettled on '{}' ({}): navigation ongoing: {}",
                    selector, operation, e.toString());
        }
    }

    private static String buildDetailedErrorMessage(String operation, Exception lastEx,
            ElementDiagnosticsCollector dc, int maxRetry, String elementState, String selector) {
        // 简洁一行格式 — 详细诊断信息（DOM context, HTML snippet 等）可到 框架 报告查看
        String cause = lastEx instanceof TimeoutError ? "TimeoutError"
            : (lastEx != null ? lastEx.getClass().getSimpleName() : "unknown");
        return String.format("[%s] %s failed after %d attempts on '%s' | page=%s title=%s obstruction=%s | cause=%s",
            elementState, operation, maxRetry + 1, selector,
            dc.getPageUrl(), dc.getPageTitle(), dc.getObstructingElements(), cause);
    }

    private static void captureFailureAndLog(String operation, String testName,
                                             ElementOperationException ex,
                                             ElementDiagnosticsCollector diagnostics) {
        // 降级为 WARN，避免与上游重试日志 + 下游 Listener 层形成三重 error 重复输出
        // 异常最终会被抛出并由 PlaywrightListener.stepFailed() 统一记录 error 日志
        logger.warn("Element operation failed: {}", ex.getMessage());
    }
}
