package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitForSelectorState;

import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 可见元素过滤视图：{@link #size()}、{@link #get(int)}、{@link #iterator()}、
 * {@link #stream()}、{@link #first()}、{@link #last()} 只暴露当前可见元素，
 * 隐藏元素不属于本视图；没有 {@code visibleSize()} / {@code visibleCount()}。
 *
 * <p>{@link #locator()} 返回整组可见元素的句柄：空组不抛错，多命中不隐式取首。</p>
 *
 * <p>本类是实时视图而非 DOM 快照：{@code get(i)} / {@code iterator()} 按索引动态解析，
 * 遍历期间 DOM 增删会导致索引漂移。需要固定本次匹配结果时用 {@link #allLocators()}，
 * 但它固定的是 Locator 引用；若 page/frame 之后重建，快照内的 Locator 可能失效。</p>
 */
public final class PageElementList extends AbstractList<PageElement> {
    private final String selector;
    private final BasePage page;
    /** iframe 嵌套路径（自顶向下）；非空时在 locator() 中以 frameLocator 逐层下钻，对齐 page.pause 录制。 */
    private final List<String> frameSegs;
    /**
     * 动态定位器供应商（角色定位等运行期才能确定定位器的场景）。
     * 与 {@link #selector} 二选一：非空时 {@link #locatorInternal()} 直接采用它，
     * 不再经 {@code page.locatorInternal(selector)} 解析。
     */
    private final Supplier<Locator> locatorSupplier;

    // ========================== 构造（线程安全） ==========================
    public PageElementList(String selector, BasePage page) {
        this(selector, page, null);
    }

    public PageElementList(String selector, BasePage page, List<String> frameSegs) {
        if (selector == null || selector.isBlank())
             {throw new IllegalArgumentException("Selector cannot be null or blank");}
        if (page == null)
             {throw new IllegalArgumentException("BasePage cannot be null");}
        this.selector = selector;
        this.page = page;
        this.frameSegs = (frameSegs == null || frameSegs.isEmpty()) ? null : new ArrayList<>(frameSegs);
        this.locatorSupplier = null;
    }

    /**
     * 基于动态 Locator 供应商构造（用于角色定位等运行期才能确定定位器的场景），
     * 与 {@link PageElement#PageElement(Supplier, String, BasePage)} 对称。
     * supplier 每次调用都会重新解析定位器，因此语言切换（{@code NLSUtils.setLanguage}）
     * 或 Page 重建后再次操作会自动生效。
     *
     * @param locatorSupplier 动态定位器供应商（如 {@code getByRole(role[, name])}）
     * @param description     描述（用于日志、诊断与截图命名），不可为空
     * @param page            所属页面
     */
    public PageElementList(Supplier<Locator> locatorSupplier, String description, BasePage page) {
        if (locatorSupplier == null)
             {throw new IllegalArgumentException("Locator supplier cannot be null");}
        if (description == null || description.isBlank())
             {throw new IllegalArgumentException("Description cannot be null or blank");}
        if (page == null)
             {throw new IllegalArgumentException("BasePage cannot be null");}
        this.locatorSupplier = locatorSupplier;
        this.selector = description;
        this.page = page;
        this.frameSegs = null;
    }

    /**
     * 页面存活性保护 + Locator 重建。
     * 不再缓存 Locator——每次调用通过 {@code page.getPage()} 触发 ensurePageValid()，
     * 确保 Page 关闭重建后返回绑定到新 Page 实例的 Locator。
     * 若元素位于 iframe 内，逐层 frameLocator 下钻。
     */
    protected Locator locatorInternal() {
        // 触发 ensurePageValid() → 如 page 已关闭则重建 page
        page.getPage();
        if (locatorSupplier != null) {
            // 动态定位（角色/多语言）：每次重新解析，切语言与 Page 重建后自动生效
            return locatorSupplier.get();
        }
        Locator base = page.locatorInternal(selector);
        if (frameSegs != null) {
            for (String seg : frameSegs) {
                base = page.getPage().frameLocator(seg).locator(base);
            }
        }
        return base;
    }

    /**
     * 返回绑定到本列表「当前匹配到的可见元素集合」的 {@link PageElement}（实时解析、不缓存 Locator）。
     * 遵循框架元素返回规则：统一返回 {@code PageElement}，不向业务泄漏 Playwright 驱动类型。
     *
     * <p>定位阶段不做数量断言：一组元素匹配到 0 个是合法状态，不抛错；
     * 多命中也不隐式取首。后续操作按 Playwright 语义处理——{@code exists()} / {@code isVisible()}
     * 返回 {@code false}，{@code waitForXxx()} 在预算内等待，需要单元素的动作（click/fill/...）
     * 以 strict 违例失败，而不是换一个元素继续执行。</p>
     *
     * <p>返回的句柄是<b>组句柄</b>：{@code waitForVisible/Exists} 等待「至少一个可见成员」，
     * {@code waitForNotVisible/NotExists} 等待「可见成员一个都不剩」，状态查询对 0 个成员返回 false；
     * 单元素状态查询（{@code isEnabled()} 等）在多命中时显式报错而不是任选其一。
     * 用 {@code nth(i)} / {@code first()} 取得具体成员后再做单元素语义的操作。</p>
     *
     * @return 绑定到该组可见元素的 PageElement；无匹配时返回一个当前不存在的元素
     */
    public PageElement locator() {
        return new PageElement(() -> locatorInternal().visible(), selector, page, true);
    }

    public String getSelector() {
        return selector;
    }

    // ========================== 核心等待 ==========================
    /**
     * 等待列表出现至少 1 个<b>可见</b>元素（与 {@link #waitForVisible(int)} 同义，保留旧方法名）。
     *
     * <p>列表整体是可见视图：只挂载但被隐藏的元素不算列表成员，也不满足本等待。
     * 需要判断 DOM 是否已挂载时，用 {@link #locator()} 之外的页面级元素定位
     * （{@code page.locator(sel).waitForExists()}），本方法不会因为隐藏元素而成功。</p>
     */
    public void waitForExists(int timeoutSec) {
        requirePositiveTimeout(timeoutSec);
        try {
            locatorInternal().visible().first().waitFor(new Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout((long) timeoutSec * 1000));
        } catch (TimeoutError e) {
            throw new IllegalStateException(
                    String.format("[%ds] No visible elements: %s", timeoutSec, selector), e);
        }
    }

    public void waitForVisible(int timeoutSec) {
        requirePositiveTimeout(timeoutSec);
        try {
            locatorInternal().visible().first().waitFor(new Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout((long) timeoutSec * 1000));
        } catch (TimeoutError e) {
            throw new IllegalStateException(String.format("[%ds] No elements visible: %s", timeoutSec, selector), e);
        }
    }

    private static void  requirePositiveTimeout(int timeoutSec) {
        if (timeoutSec <= 0) {
            throw new IllegalArgumentException("timeoutSec must be > 0");
        }
    }

    /**
     * 等待<b>可见</b>元素数量 ≥ expectCount
     *
     * 使用 Playwright 原生 Locator.waitFor() 而非忙等轮询，避免 CPU 浪费。
     * 策略：
     * 1. expectCount == 0：立即返回（无需等待）
     * 2. 先等待第 expectCount 个可见元素 ATTACHED（Playwright 原生等待，零 CPU 开销）
     * 3. 确认可见数量达标
     *
     * @param expectCount 期望的最小可见元素数量
     * @param timeoutSec  超时时间（秒，必须 &gt; 0，避免 0 变成无限等待）
     */
    public void waitForCount(int expectCount, int timeoutSec) {
        if (expectCount <= 0) {
            return;
        }
        requirePositiveTimeout(timeoutSec);

        long timeoutMs = (long) timeoutSec * 1000;

        try {
            // 使用 Playwright 原生等待：等待第 expectCount 个可见元素出现
            locatorInternal().visible().nth(expectCount - 1).waitFor(new Locator.WaitForOptions()
                    .setState(WaitForSelectorState.ATTACHED)
                    .setTimeout(timeoutMs));

            int actual = size();
            if (actual < expectCount) {
                throw new IllegalStateException(
                        String.format("Expected >= %d visible, found %d: %s", expectCount, actual, selector));
            }
        } catch (TimeoutError e) {
            int actual = size();
            throw new IllegalStateException(
                    String.format("Timeout after %ds: expected >= %d visible, found %d: %s",
                            timeoutSec, expectCount, actual, selector), e);
        }
    }

    // ========================== 大小（实时查询 DOM，只计可见项） ==========================
    /**
     * 列表大小 = 当前 DOM 中<b>可见</b>的匹配元素数量，即时查询、不等待。
     * <p>隐藏元素（display:none / visibility:hidden / 零尺寸祖先隐藏）不计入，也不会通过
     * {@link #get(int)} / {@link #iterator()} / {@link #stream()} 返回。</p>
     */
    @Override
    public int size() {
        return locatorInternal().visible().count();
    }

    // 默认超时按需读取，避免配置运行期变更后列表仍使用构造时快照。
    // ceil + 下限 1，避免 <1000ms 时整数除法得 0 → setTimeout(0) 永不超时；与 PageElement 对齐。
    private int defaultTimeoutSec() {
        return Math.max(1, (int) Math.ceil(
                PlaywrightManager.config().getElementCheckTimeout() / 1000.0));
    }

    /**
     * 兼容旧语义的「有界等待后返回可见数量」：在 timeoutSec 内等待至少 1 个可见元素，
     * 再返回可见总数；超时返回 0。
     */
    public int size(int timeoutSec) {
        try {
            waitForCount(1, timeoutSec);
            return size();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    // ========================== 获取元素 ==========================
    @Override
    public PageElement get(int index) {
        return getAt(index, size());
    }

    /**
     * 已持有列表数量的内部取元素路径：复用调用方算出的 count，跳过 {@link #size()} 的重复往返。
     * 索引上界仍按传入的 count 校验，行为与 {@link #get(int)} 一致。
     */
    private PageElement getAt(int index, int knownCount) {
        Objects.checkIndex(index, knownCount);
        return new PageElementWithIndex(selector, page, index, frameSegs, locatorSupplier);
    }

    // ========================== 迭代器 ==========================
    @Override
    public Iterator<PageElement> iterator() {
        int count = size();
        if (count == 0)  {return Collections.emptyIterator();}

        return new Iterator<>() {
            private int idx = 0;

            @Override
            public boolean hasNext() {
                return idx < count;
            }

            @Override
            public PageElement next() {
                if (!hasNext())  {throw new NoSuchElementException();}
                return getAt(idx++, count);
            }
        };
    }

    // ========================== 空判断 ==========================
    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    /** 在指定超时内等待列表至少出现 1 个可见元素；超时返回 {@code true}。 */
    public boolean isEmpty(int timeoutSec) {
        try {
            waitForCount(1, timeoutSec);
            return false;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    public boolean hasElements() {
        return !isEmpty();
    }

    // ========================== 快捷方法 ==========================
    /**
     * 返回第一个<b>可见</b>元素（即时查询）。无可见元素时抛异常，隐藏元素不会被返回。
     */
    public PageElement first() {
        int count = locatorInternal().visible().count();
        if (count == 0) {
            throw new IllegalStateException("Element list has no visible element, cannot get first: " + selector);
        }
        return new PageElement(() -> locatorInternal().visible().first(), selector, page);
    }

    /**
     * 返回最后一个<b>可见</b>元素（即时查询）。无可见元素时抛异常，隐藏元素不会被返回。
     */
    public PageElement last() {
        int count = locatorInternal().visible().count();
        if (count == 0) {
            throw new IllegalStateException("Element list has no visible element, cannot get last: " + selector);
        }
        return new PageElement(() -> locatorInternal().visible().last(), selector, page);
    }

    /**
     * 返回当前匹配到的所有<b>可见</b> Locator 的快照包装（即时查询、不等待）。
     * 多元素列表不会再因为 {@code locator.waitFor} 的 strict 校验而失败。
     *
     * <p>快照只固定本次匹配到的 Locator 引用，不复制 DOM 元素。调用后 DOM 增删仍可能让
     * 索引型 Locator 漂移；若 page/frame 被重建，这些 Locator 也可能失效。需要持续跟随实时视图时
     * 应使用 {@link #get(int)} / {@link #iterator()}，并接受索引漂移语义。</p>
     */
    public List<PageElement> allLocators() {
        return locatorInternal().visible().all().stream()
                .map(loc -> new PageElement(() -> loc, selector, page))
                .collect(Collectors.toList());
    }

    /**
     * 流式遍历使用当前 DOM 快照：只包含可见元素，隐藏元素不会返回；空列表不会触发
     * {@code AbstractCollection} 默认的 {@code size()+get()} 隐式等待。
     */
    @Override
    public Stream<PageElement> stream() {
        return allLocators().stream();
    }

    public void waitFor() {
        waitForVisible(defaultTimeoutSec());
    }

    // ========================== 索引定位器内部类 ==========================
    private static final class PageElementWithIndex extends PageElement {
        private final int index;
        /** 与父列表同源的动态定位器供应商；非空时优先于 selector 解析（同父列表语义）。 */
        private final Supplier<Locator> locatorSupplier;

        private PageElementWithIndex(String selector, BasePage page, int index, List<String> frameSegs,
                                    Supplier<Locator> locatorSupplier) {
            super(selector + " >> nth=" + index, page, frameSegs);
            this.index = index;
            this.locatorSupplier = locatorSupplier;
        }

        /**
         * 复用父列表的定位策略获取第 index 个<b>可见</b>元素的定位器：
         * <ul>
         *   <li>父列表为角色/NLS 动态定位（{@code locatorSupplier != null}）⇒
         *       {@code supplier.get().visible().nth(index)}，<b>绝不</b>回退到把描述串当 CSS 选择器解析；</li>
         *   <li>父列表为选择器定位 ⇒ {@code super.locatorInternal().visible().nth(index)}（selector + frame 下钻）。</li>
         * </ul>
         * Locator 不缓存——父类的 locator() 每次动态绑定新 Page 实例，页面切换后自动使用新的 Page 重新创建。
         */
        @Override
        protected Locator locatorInternal() {
            if (locatorSupplier != null) {
                return locatorSupplier.get().visible().nth(index);
            }
            return super.locatorInternal().visible().nth(index);
        }
    }
}
