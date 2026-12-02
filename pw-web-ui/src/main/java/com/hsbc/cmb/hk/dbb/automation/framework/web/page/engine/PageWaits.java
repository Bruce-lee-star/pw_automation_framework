package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bridge.MonitorAssertionCheckpoint;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 等待 / 重试 / 断言子模块（T5-5 拆分）。
 * <p>原 {@link BasePage} 的 {@code waitFor*} / {@code retry*} / {@code shouldBe*} 方法体下沉至此。
 * <p>仅依赖 {@link BasePage} 公开 API（{@code element()} / {@code locator()} / {@code getPage()}），
 * 其中 {@code getPage()} 内部已触发 {@code ensurePageValid()}，故行为与原实现零差异；公开 API 不变。
 */
public final class PageWaits {

    private static final Logger log = LoggerFactory.getLogger(PageWaits.class);

    private PageWaits() {
        // 纯静态工具类，禁止实例化
    }

    /** 等待元素进入可编辑状态（超时毫秒）。 */
    public static void waitForElementEditable(BasePage bp, String selector, int timeout) {
        bp.element(selector).waitForEditable(timeout);
    }

    /** 等待元素变为可用（enabled）。 */
    public static void waitForElementEnabled(BasePage bp, String selector, int timeout) {
        bp.element(selector).waitForEnabled(timeout);
    }

    /** 等待元素变为不可用（disabled）。 */
    public static void waitForElementDisabled(BasePage bp, String selector, int timeout) {
        bp.element(selector).waitForDisabled(timeout);
    }

    /** 等待元素变为已勾选（checked）。 */
    public static void waitForElementChecked(BasePage bp, String selector, int timeout) {
        bp.element(selector).waitForChecked(timeout);
    }

    /** 等待元素变为未勾选。 */
    public static void waitForElementNotChecked(BasePage bp, String selector, int timeout) {
        bp.element(selector).waitForNotChecked(timeout);
    }

    /** 等待网络空闲（超时毫秒，与 {@link #waitForElementEditable} 单位一致，对齐 Playwright 原生 API）。 */
    public static void waitForNetworkIdle(BasePage bp, int timeout) {
        // 长等待前先推进已到达的响应并判定；等待结束再判定一次，避免断言被加载等待吞到步骤末尾。
        MonitorAssertionCheckpoint.checkNow();
        bp.getPage().waitForLoadState(LoadState.NETWORKIDLE,
                new Page.WaitForLoadStateOptions().setTimeout(timeout));
        MonitorAssertionCheckpoint.checkNow();
    }

    /** 等待页面完全加载（超时毫秒，与 {@link #waitForElementEditable} 单位一致）。 */
    public static void waitForPageFullyLoaded(BasePage bp, int timeout) {
        MonitorAssertionCheckpoint.checkNow();
        bp.getPage().waitForLoadState(LoadState.LOAD,
                new Page.WaitForLoadStateOptions().setTimeout(timeout));
        MonitorAssertionCheckpoint.checkNow();
    }

    /** 等待 DOM 内容加载完成（超时毫秒，与 {@link #waitForElementEditable} 单位一致）。 */
    public static void waitForDOMContentLoaded(BasePage bp, int timeout) {
        MonitorAssertionCheckpoint.checkNow();
        bp.getPage().waitForLoadState(LoadState.DOMCONTENTLOADED,
                new Page.WaitForLoadStateOptions().setTimeout(timeout));
        MonitorAssertionCheckpoint.checkNow();
    }

    /**
     * 等待页面上出现<b>可见</b>的指定文本。
     * 页面级不另写一套判据：下沉到 {@code body} 元素的 {@code getByText().waitFor(VISIBLE)}，
     * 超时与异常诊断都与元素级同源。
     */
    public static void waitForTextVisible(BasePage bp, String text) {
        bp.element("body").waitForTextVisible(text);
    }

    /** @param timeoutSec 总超时秒数（与元素级 waitForTextVisible 同单位） */
    public static void waitForTextVisible(BasePage bp, String text, int timeoutSec) {
        bp.element("body").waitForTextVisible(text, timeoutSec);
    }

    /** 等待页面上存在指定文本（含不可见节点，对齐 Playwright {@code ATTACHED}）。 */
    public static void waitForTextExists(BasePage bp, String text) {
        bp.element("body").waitForTextExists(text);
    }

    /** @param timeoutSec 总超时秒数（与元素级 waitForTextExists 同单位） */
    public static void waitForTextExists(BasePage bp, String text, int timeoutSec) {
        bp.element("body").waitForTextExists(text, timeoutSec);
    }

    public static void shouldBeVisible(BasePage bp, String selector) {
        if (!bp.locator(selector).isVisible()) {
            throw new ElementException("Element should be visible: " + selector);
        }
    }

    public static void shouldBeNotVisible(BasePage bp, String selector) {
        if (!bp.locator(selector).isNotVisible()) {
            throw new ElementException("Element should be hidden: " + selector);
        }
    }

    public static boolean retryWithValidation(BasePage bp, Runnable operation, BooleanSupplier validation,
                                              int maxRetries, String desc) {
        return retryWithValidation(bp, operation, validation, maxRetries,
                WebFrameworkConfig.PLAYWRIGHT_WAITS_RETRY_INTERVAL_DEFAULT_MS.getIntValue(), desc);
    }

    public static void retry(BasePage bp, Runnable runnable, String desc) {
        retry(bp, runnable,
                WebFrameworkConfig.PLAYWRIGHT_WAITS_RETRY_COUNT.getIntValue(),
                WebFrameworkConfig.PLAYWRIGHT_WAITS_RETRY_INTERVAL_MS.getIntValue(), desc);
    }

    /**
     * 通用重试（签名与语义保持不变）。
     *
     * <p><b>D1-1：根因不再丢失</b> —— 旧实现只把<b>最后一次</b>异常作为 cause 抛出，
     * 首次（往往才是根因）与中间的异常全部丢失，排障只能看到"最后一次失败"的表象。
     * 现在各次尝试的异常都会被保留：最后一次作 cause，<b>首次及中间异常作 suppressed</b>。
     */
    public static void retry(BasePage bp, Runnable runnable, int retries, int intervalMs, String desc) {
        List<Throwable> failures = new ArrayList<>();
        for (int i = 0; i <= retries; i++) {
            // 等待/重试循环切片：每轮先推进响应轮询并检查 MONITOR 断言，失败即时抛错。
            MonitorAssertionCheckpoint.checkNow();
            try {
                runnable.run();
                return;
            } catch (Exception e) {
                failures.add(e);
                if (i == retries) {
                    throw buildRetryFailure(desc, failures);
                }
                bp.getPage().waitForTimeout((double) intervalMs);
            }
        }
    }

    /**
     * 带校验的重试（返回是否成功）。
     *
     * <p><b>D1-1：轮询改为条件驱动</b> —— 旧实现每次失败后都盲睡满整个
     * {@code retryIntervalMs}；现在改为<b>等待校验条件成立即继续</b>（小步长探测），
     * 条件一满足立刻进入下一次尝试，不再无谓等待。
     */
    public static boolean retryWithValidation(BasePage bp, Runnable operation, BooleanSupplier validation,
                                              int maxRetries, int retryIntervalMs, String desc) {
        for (int i = 0; i <= maxRetries; i++) {
            // 同上：长等待被切成小步，断言不会被元素重试循环阻塞。
            MonitorAssertionCheckpoint.checkNow();
            try {
                operation.run();
                if (validation.getAsBoolean())  {return true;} 
            } catch (Exception e) {
                // 验证失败或操作抛异常：等待后重试（重试路径属预期，但不得静默，D7-3）
                log.debug("[PageWaits] retry attempt failed, will retry: {}", e.toString());
            }
            if (i < maxRetries) {
                waitUntil(bp, validation, retryIntervalMs);
            }
        }
        return false;
    }

    // ═══════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════

    /**
     * 以小步长等待条件成立，<b>成立即返回</b>（避免固定间隔盲等）。
     *
     * <p>轮询步长取 {@code playwright.polling.interval}（该键的语义 = 「各种等待方法的轮询检查间隔」）；
     * 2026-10-10 修正接线：原实现读 {@code playwright.waits.poll.step.ms}（默认 50ms，用户配置里未声明），
     * 与用户配置的轮询间隔脱节，且 50ms 的步长会把条件探测（可能触达浏览器）打到 20 次/秒。</p>
     */
    private static void waitUntil(BasePage bp, BooleanSupplier condition, int maxWaitMs) {
        long deadline = FrameworkClock.currentTimeMillis() + Math.max(0, maxWaitMs);
        while (FrameworkClock.currentTimeMillis() < deadline) {
            // 小步长轮询天然是业务线程安全点：每个切片都推进一次 MONITOR 断言结算。
            MonitorAssertionCheckpoint.checkNow();
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (Exception e) {
                // 条件校验本身抛异常：继续等至超时
                log.debug("[PageWaits] validation check threw during wait: {}", e.toString());
            }
            long remaining = deadline - FrameworkClock.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            bp.getPage().waitForTimeout((double) Math.min(
                    WebFrameworkConfig.PLAYWRIGHT_POLLING_INTERVAL.getLongValue(), remaining));
        }
    }

    /**
     * 汇总重试失败：最后一次异常作 cause，<b>首次及其余尝试的异常作 suppressed</b>（D1-1）。
     * 这样"最后一次的表象"与"首次的根因"都能在堆栈里看到。
     */
    private static RuntimeException buildRetryFailure(String desc, List<Throwable> failures) {
        if (failures.isEmpty()) {
            return new RuntimeException("Retry failed: " + desc);
        }
        Throwable last = failures.getLast();
        RuntimeException out = new RuntimeException(
                "Retry failed: " + desc + " (attempts=" + failures.size() + ")", last);
        for (int i = 0; i < failures.size() - 1; i++) {
            out.addSuppressed(failures.get(i));
        }
        return out;
    }
}
