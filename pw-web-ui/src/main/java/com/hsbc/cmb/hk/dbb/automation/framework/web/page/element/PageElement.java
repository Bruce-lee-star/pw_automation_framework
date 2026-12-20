package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementNotFoundException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bridge.MonitorAssertionCheckpoint;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.PageInteractions;
import com.hsbc.cmb.hk.dbb.automation.framework.web.utils.TextNormalizer;
import java.util.ArrayList;
import java.util.List;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.DropPayload;
import com.microsoft.playwright.options.MouseButton;
import com.microsoft.playwright.options.SelectOption;
import com.microsoft.playwright.options.WaitForSelectorState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class PageElement {
    private static final Logger logger = LoggerFactory.getLogger(PageElement.class);

    private final String selector;
    private final BasePage page;
    private Supplier<Locator> locatorSupplier;
    /** iframe 嵌套路径（自顶向下）；非空时在 locator() 中以 frameLocator 逐层下钻，对齐 page.pause 录制。 */
    private final List<String> frameSegs;
    /**
     * 组句柄标记：由 {@link PageElementList#locator()} 创建，底层定位器绑定「整组匹配元素」。
     *
     * <p>组句柄与单元素句柄的区别只在两处：状态查询 / 正向等待按「集合中至少一个」执行，
     * 反向等待按「集合中一个都不剩」执行；需要落到某个具体元素的动作（click/fill/getText...）
     * 仍然保持 Playwright strict 语义，多命中即失败，绝不隐式取首。</p>
     */
    private final boolean group;

    // ==================== Constructor ====================
    public PageElement(String selector, BasePage page) {
        this(selector, page, null);
    }

    /**
     * 带 iframe 嵌套路径的构造（对齐 page.pause() 的 frameLocator 录制）。
     * frameSegs 非空时，底层 Locator 会以 {@code page.frameLocator(seg).locator(...)} 逐层包裹，
     * 使 css/xpath 选择器能命中 iframe 内的真实元素。
     */
    public PageElement(String selector, BasePage page, List<String> frameSegs) {
        if (selector == null || selector.isBlank()) {
            throw new IllegalArgumentException("Selector cannot be null or blank");
        }
        if (page == null) {
            throw new IllegalArgumentException("BasePage cannot be null");
        }
        this.selector = selector;
        this.page = page;
        this.frameSegs = (frameSegs == null || frameSegs.isEmpty()) ? null : new ArrayList<>(frameSegs);
        this.group = false;
    }

    /**
     * 基于动态 Locator 供应商构造（用于 NLS / 角色定位等运行时才能确定定位器的场景）。
     * supplier 每次调用都会重新解析定位器，因此语言切换 / Page 重建后自动生效，
     * 并复用本类的重试 / 诊断 / 截图全套能力。
     *
     * @param locatorSupplier 动态定位器供应商
     * @param description     描述（用于日志、诊断与截图命名），不可为空
     * @param page            所属页面
     */
    public PageElement(Supplier<Locator> locatorSupplier, String description, BasePage page) {
        this(locatorSupplier, description, page, false);
    }

    /**
     * 组句柄构造：把「一组元素」当作一个逻辑元素使用（供 {@link PageElementList#locator()} 调用）。
     *
     * @param locatorSupplier 动态定位器供应商（返回整组匹配）
     * @param description     描述
     * @param page            所属页面
     * @param group           是否为组句柄
     */
    PageElement(Supplier<Locator> locatorSupplier, String description, BasePage page, boolean group) {
        if (locatorSupplier == null) {
            throw new IllegalArgumentException("Locator supplier cannot be null");
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("Description cannot be null or blank");
        }
        if (page == null) {
            throw new IllegalArgumentException("BasePage cannot be null");
        }
        this.locatorSupplier = locatorSupplier;
        this.selector = description;
        this.page = page;
        this.frameSegs = null;
        this.group = group;
    }

    /** 是否为组句柄（绑定整组匹配元素，而非单个元素）。 */
    boolean isGroupHandle() {
        return group;
    }

    public String getSelector() {
        return selector;
    }

    public BasePage getPage() {
        return page;
    }

    /**
     * 页面存活性保护 + Locator 重建。
     * 不再缓存 Locator——每次调用通过 {@code page.getPage()} 触发 ensurePageValid()，
     * 确保 Page 关闭重建后返回绑定到新 Page 实例的 Locator。
     * 若提供了动态定位器供应商（NLS / 角色定位），优先使用之，实现语言切换后自动重解析。
     */
    protected Locator locatorInternal() {
        // 触发 ensurePageValid() → 如 page 已关闭则重建 page
        page.getPage();
        Locator base;
        if (locatorSupplier != null) {
            base = locatorSupplier.get();
        } else {
            base = page.locatorInternal(selector);
        }
        // 对齐 page.pause() 的 frameLocator 录制：元素位于 iframe 内时逐层下钻到 iframe 中的真实元素。
        if (frameSegs != null) {
            for (String seg : frameSegs) {
                base = page.getPage().frameLocator(seg).locator(base);
            }
        }
        return base;
    }

    /**
     * 定位到「同一定位器匹配的一组元素」中的第 index 个（0-based），对齐 Playwright 的
     * {@code locator.nth(index)}。用于页面上存在多个同 role+name/文本的元素时（如多条
     * “Click here to download” 链接）精确选中其中之一。
     *
     * <p>返回的新 {@link PageElement} 复用本类全套重试 / 诊断 / 截图能力，且底层
     * 定位器动态解析——页面切换 / 语言切换后仍自动生效。
     *
     * @param index 0-based 序号
     * @return 指向第 index 个匹配元素的 PageElement
     */
    public PageElement nth(int index) {
        return new PageElement(() -> locatorInternal().nth(index),
                selector + " >> nth=" + index, page, false);
    }

    // ==================== 组合定位：filter / or（收口 Playwright Locator 组合能力） ====================
    /**
     * 按可见文本过滤（对齐 Playwright {@code Locator.filter(hasText)}）。
     * 返回的新 {@link PageElement} 复用本类全套重试 / 诊断 / 截图能力。
     *
     * @param text 过滤文本（子串匹配）
     * @return 过滤后的 PageElement
     */
    public PageElement filter(String text) {
        return new PageElement(() -> locatorInternal().filter(
                        new Locator.FilterOptions().setHasText(text)),
                selector + " >> filter(text=" + text + ")", page, group);
    }

    /** 无参过滤（保留原定位器语义，等价 {@code Locator.filter()}）。 */
    public PageElement filter() {
        return new PageElement(() -> locatorInternal().filter(),
                selector + " >> filter()", page, group);
    }

    /**
     * 过滤出包含指定子元素者（对齐 Playwright {@code Locator.filter(has)}）。
     *
     * @param has 作为“包含”条件的子元素定位器
     * @return 过滤后的 PageElement
     */
    public PageElement filterBy(PageElement has) {
        Objects.requireNonNull(has, "has locator cannot be null");
        return new PageElement(() -> locatorInternal().filter(
                        new Locator.FilterOptions().setHas(has.locatorInternal())),
                selector + " >> filter(has=" + has.getSelector() + ")", page, group);
    }

    /**
     * 过滤掉包含指定子元素者（对齐 Playwright {@code Locator.filter(hasNot)}）。
     *
     * @param hasNot 作为“排除”条件的子元素定位器
     * @return 过滤后的 PageElement
     */
    public PageElement filterNot(PageElement hasNot) {
        Objects.requireNonNull(hasNot, "hasNot locator cannot be null");
        return new PageElement(() -> locatorInternal().filter(
                        new Locator.FilterOptions().setHasNot(hasNot.locatorInternal())),
                selector + " >> filter(hasNot=" + hasNot.getSelector() + ")", page, group);
    }

    /**
     * 逻辑或：本元素或 other（对齐 Playwright {@code Locator.or}）。
     *
     * @param other 备选定位器
     * @return 两者并集的 PageElement
     */
    public PageElement or(PageElement other) {
        Objects.requireNonNull(other, "other locator cannot be null");
        return new PageElement(() -> locatorInternal().or(other.locatorInternal()),
                selector + " | " + other.getSelector(), page, group);
    }

    /**
     * 只保留当前定位器匹配的可见元素（对齐 Playwright 1.63 {@code Locator.visible()}）。
     *
     * <p>可见性在每次使用定位器时重新判定，而不是在本方法调用时快照；需要匹配隐藏元素时仍走
     * {@link #filter()} 的 {@code setVisible(false)} 语义。返回的新 {@link PageElement} 复用本类
     * 全套重试 / 诊断 / 截图能力。</p>
     *
     * @return 只匹配可见元素的 PageElement
     */
    public PageElement visible() {
        return new PageElement(() -> locatorInternal().visible(),
                selector + " >> visible()", page, group);
    }

    /**
     * 把当前定位器限制在给定父元素范围内（对齐 Playwright 1.64 {@code Locator.within(Locator)}）。
     *
     * <p>与 {@link #child(String)} 的后代下钻不同，{@code within} 是「本定位器」与「父定位器内部」的交集；
     * 相对定位（如 {@link #nth(int)}）会在每个父元素内分别解析。</p>
     *
     * @param parent 父元素定位器
     * @return 限定在 parent 范围内的 PageElement
     */
    public PageElement within(PageElement parent) {
        Objects.requireNonNull(parent, "parent locator cannot be null");
        return new PageElement(() -> locatorInternal().within(parent.locatorInternal()),
                selector + " >> within(" + parent.getSelector() + ")", page, group);
    }

    /**
     * {@link #within(PageElement)} 的 framework-internal 重载，供已有裸 Locator 的绑定层使用。
     *
     * @param parent 父 Locator
     * @return 限定在 parent 范围内的 PageElement
     */
    public PageElement within(Locator parent) {
        Objects.requireNonNull(parent, "parent locator cannot be null");
        return new PageElement(() -> locatorInternal().within(parent),
                selector + " >> within(locator)", page);
    }

    /**
     * 归一化定位器（对齐 Playwright {@code Locator.normalize()}），返回的新元素在诊断时更稳定。
     *
     * @return 归一化后的 PageElement
     */
    public PageElement normalize() {
        return new PageElement(() -> locatorInternal().normalize(),
                selector + " >> normalize()", page);
    }

    /**
     * 将定位器归一化为可复制的 Playwright Java 代码（如 {@code getByRole(...)}）。
     *
     * <p>这是 Playwright codegen 从 AI 模式 aria ref 生成稳定定位器代码的同一条路径，供 codegen /
     * 诊断侧复用；业务断言仍应通过 {@link PageElement} 完成。</p>
     *
     * @return 归一化后的 Locator 代码字符串
     */
    public String normalizedLocatorCode() {
        return locatorInternal().normalize().toString();
    }

    /**
     * 给定位器附加描述（Playwright 1.53 {@code Locator.describe}），返回<b>新的</b> {@link PageElement}。
     *
     * <p>描述只进 trace / 报告，不改变定位语义；底层仍为动态解析，不暴露裸 Locator。
     *
     * @param description 描述（不得为空）
     * @return 带描述的新 PageElement
     */
    public PageElement describe(String description) {
        Objects.requireNonNull(description, "description cannot be null");
        if (description.isBlank()) {
            throw new IllegalArgumentException("description cannot be blank");
        }
        return new PageElement(() -> locatorInternal().describe(description), description, page, group);
    }

    // ==================== Role 定位：在已定位元素上下文内按 ARIA role 向下定位（对齐 Playwright Locator.getByRole） ====================
    /**
     * 按 ARIA role 定位本元素上下文内的子元素（对齐 Playwright {@code locator.getByRole(role)}）。
     *
     * <p>业务侧"明确 Role 角色定位方法"（2026-10-31 用户需求）：BasePage 已有整页级
     * {@code elementByRole} 系列，本方法族补齐<b>元素级向下定位</b>——先定位容器（如对话框/
     * 表单/卡片），再在其内按 role 找目标元素，避免全页 role 匹配歧义。返回的新
     * {@link PageElement} 复用本类全套重试 / 诊断 / 截图能力，底层定位器动态解析。</p>
     *
     * @param role ARIA role（如 {@code AriaRole.BUTTON} / {@code AriaRole.LINK}）
     * @return 按 role 定位的 PageElement
     */
    public PageElement role(AriaRole role) {
        Objects.requireNonNull(role, "role cannot be null");
        return new PageElement(() -> locatorInternal().getByRole(role),
                selector + " >> role=" + role, page);
    }

    /**
     * 按 ARIA role + accessible name 定位（对齐 Playwright {@code getByRole(role, {name})}）。
     *
     * @param role ARIA role
     * @param name accessible name（子串匹配；要精确匹配用 {@link #role(AriaRole, String, boolean)}）
     * @return 定位结果
     */
    public PageElement role(AriaRole role, String name) {
        Objects.requireNonNull(role, "role cannot be null");
        Objects.requireNonNull(name, "name cannot be null");
        return new PageElement(() -> locatorInternal().getByRole(role,
                        new Locator.GetByRoleOptions().setName(name)),
                selector + " >> role=" + role + " name=" + name, page);
    }

    /**
     * 按 ARIA role + accessible name 定位（可指定精确匹配）。
     *
     * @param role  ARIA role
     * @param name  accessible name
     * @param exact {@code true} 精确匹配 whole word（区分大小写、不做子串）
     * @return 定位结果
     */
    public PageElement role(AriaRole role, String name, boolean exact) {
        Objects.requireNonNull(role, "role cannot be null");
        Objects.requireNonNull(name, "name cannot be null");
        return new PageElement(() -> locatorInternal().getByRole(role,
                        new Locator.GetByRoleOptions().setName(name).setExact(exact)),
                selector + " >> role=" + role + " name=" + name + (exact ? " exact" : ""), page);
    }

    /**
     * 按 ARIA role + accessible name 正则定位（对齐 Playwright {@code getByRole(role, {name: pattern})}）。
     *
     * @param role        ARIA role
     * @param namePattern accessible name 正则（Java {@link Pattern}）
     * @return 定位结果
     */
    public PageElement role(AriaRole role, Pattern namePattern) {
        Objects.requireNonNull(role, "role cannot be null");
        Objects.requireNonNull(namePattern, "namePattern cannot be null");
        return new PageElement(() -> locatorInternal().getByRole(role,
                        new Locator.GetByRoleOptions().setName(namePattern)),
                selector + " >> role=" + role + " name~" + namePattern.pattern(), page);
    }

    /**
     * 按 ARIA role + 完整 {@link Locator.GetByRoleOptions} 定位（透传：level / checked /
     * pressed / selected / disabled / expanded / includeHidden 等）。
     *
     * @param role    ARIA role
     * @param options Playwright 角色选项（可空——空时等价 {@link #role(AriaRole)}）
     * @return 定位结果
     */
    public PageElement role(AriaRole role, Locator.GetByRoleOptions options) {
        Objects.requireNonNull(role, "role cannot be null");
        if (options == null) {
            return role(role);
        }
        return new PageElement(() -> locatorInternal().getByRole(role, options),
                selector + " >> role=" + role + " (options)", page);
    }

    // ==================== 相对定位族：在已定位元素内按文本/标签/占位符/test-id/title/alt 向下定位（对齐 Playwright Locator.getBy*） ====================
    /**
     * 按可见文本定位本元素上下文内的子元素（对齐 Playwright {@code locator.getByText(text)}）。
     *
     * <p>与 {@link #role(AriaRole, String)} 互补：role 按语义角色找目标，text 按<b>可见文本</b>
     * 找目标——elementByRole 定位容器后，容器内按文本相对定位是该族的典型用法。</p>
     *
     * @param text 期望子元素包含的文本（子串匹配；精确匹配用 {@link #text(String, boolean)}）
     * @return 定位结果
     */
    public PageElement text(String text) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByText(text),
                selector + " >> text=" + text, page);
    }

    /**
     * 按可见文本定位子元素（可指定精确匹配）。
     *
     * @param text  期望文本
     * @param exact {@code true} 精确匹配（区分大小写、不做子串）
     * @return 定位结果
     */
    public PageElement text(String text, boolean exact) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByText(text,
                        new Locator.GetByTextOptions().setExact(exact)),
                selector + " >> text=" + text + (exact ? " exact" : ""), page);
    }

    /**
     * 按可见文本正则定位子元素。
     *
     * @param textPattern 文本正则（Java {@link Pattern}）
     * @return 定位结果
     */
    public PageElement text(Pattern textPattern) {
        Objects.requireNonNull(textPattern, "textPattern cannot be null");
        return new PageElement(() -> locatorInternal().getByText(textPattern),
                selector + " >> text~" + textPattern.pattern(), page);
    }

    /**
     * 按关联 label 定位子元素（对齐 Playwright {@code locator.getByLabel(label)}，可命中输入框/
     * 下拉等表单控件）。
     *
     * @param label label 文本（子串匹配）
     * @return 定位结果
     */
    public PageElement label(String label) {
        Objects.requireNonNull(label, "label cannot be null");
        return new PageElement(() -> locatorInternal().getByLabel(label),
                selector + " >> label=" + label, page);
    }

    /**
     * 按关联 label 定位子元素（可指定精确匹配）。
     *
     * @param label label 文本
     * @param exact {@code true} 精确匹配
     * @return 定位结果
     */
    public PageElement label(String label, boolean exact) {
        Objects.requireNonNull(label, "label cannot be null");
        return new PageElement(() -> locatorInternal().getByLabel(label,
                        new Locator.GetByLabelOptions().setExact(exact)),
                selector + " >> label=" + label + (exact ? " exact" : ""), page);
    }

    /**
     * 按 placeholder 占位符定位子元素（对齐 Playwright {@code locator.getByPlaceholder(text)}）。
     *
     * @param text placeholder 文本（子串匹配）
     * @return 定位结果
     */
    public PageElement placeholder(String text) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByPlaceholder(text),
                selector + " >> placeholder=" + text, page);
    }

    /**
     * 按 placeholder 占位符正则定位子元素。
     *
     * @param textPattern placeholder 正则
     * @return 定位结果
     */
    public PageElement placeholder(Pattern textPattern) {
        Objects.requireNonNull(textPattern, "textPattern cannot be null");
        return new PageElement(() -> locatorInternal().getByPlaceholder(textPattern),
                selector + " >> placeholder~" + textPattern.pattern(), page);
    }

    /**
     * 按 test-id 属性定位子元素（对齐 Playwright {@code locator.getByTestId(testId)}，
     * 命中 {@code data-testid/data-test-id/data-test} 等）。
     *
     * @param testId test-id 值
     * @return 定位结果
     */
    public PageElement testId(String testId) {
        Objects.requireNonNull(testId, "testId cannot be null");
        return new PageElement(() -> locatorInternal().getByTestId(testId),
                selector + " >> testId=" + testId, page);
    }

    /**
     * 按 title 属性定位子元素（对齐 Playwright {@code locator.getByTitle(text)}）。
     *
     * @param text title 属性文本（子串匹配）
     * @return 定位结果
     */
    public PageElement title(String text) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByTitle(text),
                selector + " >> title=" + text, page);
    }

    /**
     * 按 title 属性定位子元素（可指定精确匹配）。
     *
     * @param text  title 属性文本
     * @param exact {@code true} 精确匹配
     * @return 定位结果
     */
    public PageElement title(String text, boolean exact) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByTitle(text,
                        new Locator.GetByTitleOptions().setExact(exact)),
                selector + " >> title=" + text + (exact ? " exact" : ""), page);
    }

    /**
     * 按 alt 属性定位子元素（对齐 Playwright {@code locator.getByAltText(text)}，常用于图片）。
     *
     * @param text alt 属性文本（子串匹配）
     * @return 定位结果
     */
    public PageElement altText(String text) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByAltText(text),
                selector + " >> altText=" + text, page);
    }

    /**
     * 按 alt 属性定位子元素（可指定精确匹配）。
     *
     * @param text  alt 属性文本
     * @param exact {@code true} 精确匹配
     * @return 定位结果
     */
    public PageElement altText(String text, boolean exact) {
        Objects.requireNonNull(text, "text cannot be null");
        return new PageElement(() -> locatorInternal().getByAltText(text,
                        new Locator.GetByAltTextOptions().setExact(exact)),
                selector + " >> altText=" + text + (exact ? " exact" : ""), page);
    }

    // ==================== Safe Execution Template（委托 ElementOperationSupport） ====================
    /**
     * 安全的 Locator 操作执行模板——统一异常翻译 + 自动诊断收集。
     * 实现下沉至 {@link ElementOperationSupport}，本方法仅做薄委托，公开行为零变更。
     */
    private <T> T executeSafely(Supplier<T> action, String operation) {
        return ElementOperationSupport.executeSafely(this::locatorInternal, selector, page, action, operation);
    }

    private void executeWithRetry(Supplier<Boolean> action, String operation) {
        ElementOperationSupport.executeWithRetry(this::locatorInternal, selector, page, action, operation);
    }

    private void executeWithRetry(Supplier<Boolean> action, String operation, String testName) {
        ElementOperationSupport.executeWithRetry(this::locatorInternal, selector, page, action, operation, testName);
    }

    // ==================== Execute with Test Name (for Screenshots) ====================
    /**
     * 执行操作并关联测试名称（用于失败截图命名）
     */
    public PageElement click(String testName) {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().click(new Locator.ClickOptions().setDelay(100).setTimeout(opTimeout()));
            PageInteractions.waitForTimeout(page, (int) PlaywrightManager.config().getElementActionPostDelay());
            return true;
        }, "click", testName);
        return this;
    }

    public PageElement fill(String text, String testName) {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().fill(text, new Locator.FillOptions().setTimeout(opTimeout()));
            return true;
        }, "fill", testName);
        return this;
    }

    // ==================== Click ====================
    public PageElement click() {
        return click(null);
    }

    public PageElement doubleClick() {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().dblclick(new Locator.DblclickOptions().setTimeout(opTimeout()));
            PageInteractions.waitForTimeout(page, (int) PlaywrightManager.config().getElementActionPostDelay());
            return true;
        }, "doubleClick");
        return this;
    }

    public PageElement rightClick() {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().click(new Locator.ClickOptions().setButton(MouseButton.RIGHT).setTimeout(opTimeout()));
            PageInteractions.waitForTimeout(page, (int) PlaywrightManager.config().getElementActionPostDelay());
            return true;
        }, "rightClick");
        return this;
    }

    /**
     * 通过 JavaScript 直接触发元素 {@code click()}（绕过 Playwright 的 actionability 检查）。
     *
     * <p>存在合理性：正常 {@link #click()} 在元素被遮罩/拦截或不可见时会被 Playwright 拒绝，
     * 此时需以 JS 方式强制触发点击。这是真实且常见的交互需求，故作为具名能力保留在元素门面，
     * 而非散落为 {@code BasePage.jsClick(String)} 这类字符串选择器入口。
     *
     * @return 当前元素（支持链式调用）
     */
    public PageElement jsClick() {
        executeWithRetry(() -> {
            // 注意：Locator.evaluate 只有 (String,Object) / (String) / (String,Object,Options) 三种重载，
            // 没有 (String,Options)。把 Options 当第 2 参会退化成 (String,Object)，使超时设定被静默丢弃，
            // 故此处显式用 3 参重载，arg 传 null（函数体 "el => el.click()" 只接收元素这一实参）。
            locatorInternal().evaluate("el => el.click()", (Object) null,
                    new Locator.EvaluateOptions().setTimeout(opTimeout()));
            return true;
        }, "jsClick");
        return this;
    }

    // ==================== Input ====================
    public PageElement fill(String text) {
        return fill(text, null);
    }

    public PageElement type(String text) {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().pressSequentially(text,
                    new Locator.PressSequentiallyOptions().setTimeout(opTimeout()));
            return true;
        }, "type");
        return this;
    }

    public PageElement clear() {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().clear(new Locator.ClearOptions().setTimeout(opTimeout()));
            return true;
        }, "clear");
        return this;
    }

    public PageElement clearAndSetValue(String text) {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().clear(new Locator.ClearOptions().setTimeout(opTimeout()));
            locatorInternal().fill(text, new Locator.FillOptions().setTimeout(opTimeout()));
            return true;
        }, "clearAndSetValue");
        return this;
    }

    public PageElement clearAndTypeSequentially(String text) {
        executeWithRetry(() -> {
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            locatorInternal().clear(new Locator.ClearOptions().setTimeout(opTimeout()));
            locatorInternal().pressSequentially(text, new Locator.PressSequentiallyOptions().setTimeout(opTimeout()));
            return true;
        }, "clearAndTypeSequentially");
        return this;
    }

    // ==================== Keyboard ====================
    /**
     * 按键（枚举重载，推荐）。组合键按顺序传入，如 {@code press(PressKey.CONTROL, PressKey.ENTER)}
     * 生成 Playwright 的 {@code "Control+Enter"}。
     *
     * @throws IllegalArgumentException 未传任何键 / 含 null
     */
    public PageElement press(PressKey... keys) {
        if (keys == null || keys.length == 0) {
            throw new IllegalArgumentException("press: at least one PressKey is required");
        }
        StringBuilder combo = new StringBuilder();
        for (PressKey k : keys) {
            if (k == null) {
                throw new IllegalArgumentException("press: null PressKey is not allowed");
            }
            if (combo.length() > 0) {
                combo.append('+');
            }
            combo.append(k.keyName());
        }
        return pressKeyName(combo.toString());
    }

    /**
     * @deprecated 用 {@link #press(PressKey...)}：字符串键名大小写/拼写敏感（如 {@code "enter"} 会抛错），
     *             枚举在编译期收口合法键名。保留仅为兼容既有调用方。
     */
    @Deprecated
    public PageElement press(String key) {
        return pressKeyName(key);
    }

    private PageElement pressKeyName(String key) {
        executeWithRetry(() -> {
            locatorInternal().press(key, new Locator.PressOptions().setTimeout(opTimeout()));
            return true;
        }, "press");
        return this;
    }

    public PageElement selectText() {
        executeWithRetry(() -> {
            locatorInternal().selectText(new Locator.SelectTextOptions().setTimeout(opTimeout()));
            return true;
        }, "selectText");
        return this;
    }

    // ==================== State Check ====================
    /**
     * 即时状态探测：元素不存在直接 {@code false}；存在则只执行一次状态查询。
     * 仅吸收探测窗口内的 {@link TimeoutError}，页面关闭、非法 selector、非 checkbox 等错误必须抛出。
     */
    private boolean stateNow(Function<Locator, Boolean> probe) {
        requireSingleForStateQuery("state query");
        Locator loc = locatorInternal();
        if (loc.count() == 0) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(probe.apply(loc));
        } catch (TimeoutError e) {
            return false;
        }
    }

    /**
     * 组句柄只有在「恰好 1 个成员」时才允许做单元素状态查询；
     * 0 个按各自方法返回 false，多于 1 个显式报错（不隐式取首）。
     */
    private void requireSingleForStateQuery(String operation) {
        if (!group) {
            return;
        }
        int matched = locatorInternal().count();
        if (matched > 1) {
            throw new IllegalStateException(operation + " requires a single element but the group matched "
                    + matched + "; use nth(index) to pick a member: " + selector);
        }
    }

    @FunctionalInterface
    private interface StateAssertion {
        void check(LocatorAssertions assertions, long timeoutMs);
    }

    /** Playwright 断言入口；单测可覆写以钉住 timeout 确实下传给断言引擎。 */
    LocatorAssertions stateAssertions(Locator target) {
        return PlaywrightAssertions.assertThat(target);
    }

    private static String describeActual(Supplier<Object> actual) {
        try {
            return String.valueOf(actual.get());
        } catch (RuntimeException e) {
            return "unavailable(" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
        }
    }

    /**
     * Playwright 断言在“元素类型不对 / 页面关闭 / 上下文销毁”等真实错误上也会抛 AssertionError，
     * 但消息中以 {@code Error: } 标记，而不是普通超时。此类错误不能降级为 false 或包装成超时异常。
     */
    private static boolean assertionIndicatesRuntimeError(AssertionError error) {
        String message = error.getMessage();
        return message != null && message.contains("Error: ");
    }

    private static PlaywrightException assertionRuntimeError(AssertionError error) {
        String message = error.getMessage() == null
                ? "Playwright assertion failed" : error.getMessage();
        return new PlaywrightException(message, error);
    }

    /** 有界状态查询：断言超时返回 false；页面关闭、非法元素等真实错误原样抛出。 */
    private boolean stateWithin(String expected, StateAssertion assertion,
                                Supplier<Object> actual, int timeoutSec) {
        requirePositiveTimeout(timeoutSec);
        requireSingleForStateQuery(expected);
        MonitorAssertionCheckpoint.checkNow();
        long timeoutMs = TimeUnit.SECONDS.toMillis(timeoutSec);
        try {
            assertion.check(stateAssertions(locatorInternal()), timeoutMs);
            return true;
        } catch (AssertionError e) {
            if (assertionIndicatesRuntimeError(e)) {
                throw assertionRuntimeError(e);
            }
            logger.debug("[stateWithin] {} not reached within {}ms for {}: actual={}",
                    expected, timeoutMs, selector, describeActual(actual));
            return false;
        }
    }

    /** 有界状态要求：断言超时包装成带期望值、实际状态与耗时的 ElementOperationException。 */
    private void requireState(String operation, String expected, StateAssertion assertion,
                              Supplier<Object> actual, int timeoutSec) {
        requirePositiveTimeout(timeoutSec);
        requireSingleForStateQuery(operation);
        MonitorAssertionCheckpoint.checkNow();
        long started = FrameworkClock.nanoTime();
        long timeoutMs = TimeUnit.SECONDS.toMillis(timeoutSec);
        try {
            assertion.check(stateAssertions(locatorInternal()), timeoutMs);
        } catch (AssertionError e) {
            if (assertionIndicatesRuntimeError(e)) {
                throw assertionRuntimeError(e);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(FrameworkClock.nanoTime() - started);
            throw new ElementOperationException(operation, selector,
                    operation + " failed within " + timeoutSec + "s (elapsed=" + elapsedMs
                            + "ms, expected=" + expected + ", actual=" + describeActual(actual)
                            + "): " + selector, e);
        }
    }

    /** clickable 是 visible && enabled 的组合语义，用两段原生断言共享一个总预算。 */
    private boolean awaitClickable(int timeoutSec, String operation, boolean throwOnTimeout) {
        requirePositiveTimeout(timeoutSec);
        requireSingleForStateQuery(operation);
        MonitorAssertionCheckpoint.checkNow();
        long started = FrameworkClock.nanoTime();
        long timeoutMs = TimeUnit.SECONDS.toMillis(timeoutSec);
        try {
            LocatorAssertions assertions = stateAssertions(locatorInternal());
            assertions.isVisible(new LocatorAssertions.IsVisibleOptions().setTimeout(timeoutMs));
            long remainingMs = Math.max(1L, timeoutMs
                    - TimeUnit.NANOSECONDS.toMillis(FrameworkClock.nanoTime() - started));
            assertions.isEnabled(new LocatorAssertions.IsEnabledOptions()
                    .setEnabled(true).setTimeout(remainingMs));
            return true;
        } catch (AssertionError e) {
            if (assertionIndicatesRuntimeError(e)) {
                throw assertionRuntimeError(e);
            }
            if (!throwOnTimeout) {
                return false;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(FrameworkClock.nanoTime() - started);
            throw new ElementOperationException(operation, selector,
                    operation + " failed within " + timeoutSec + "s (elapsed=" + elapsedMs
                            + "ms, expected=visible && enabled, actual="
                            + describeActual(() -> stateNow(PageElement::clickableProbe))
                            + "): " + selector, e);
        }
    }

    /** 等待目标：组句柄等待「至少一个成员」，单元素句柄等待自身。 */
    private Locator waitTarget() {
        return group ? locatorInternal().first() : locatorInternal();
    }

    /**
     * 等待「整组一个都不剩」。用 Playwright 断言在 expect 预算内自动重试，框架不手写轮询。
     * 组句柄绑定的是可见视图，因此「不可见」与「不存在」都落在「可见成员数为 0」上。
     */
    private void waitForEmpty(int timeoutSec,
            BiFunction<TimeoutError, Integer, RuntimeException> onTimeout,
            BiFunction<PlaywrightException, Integer, RuntimeException> onOther) {
        requirePositiveTimeout(timeoutSec);
        MonitorAssertionCheckpoint.checkNow();
        try {
            stateAssertions(locatorInternal()).hasCount(0,
                    new LocatorAssertions.HasCountOptions()
                            .setTimeout(TimeUnit.SECONDS.toMillis(timeoutSec)));
        } catch (AssertionError e) {
            if (assertionIndicatesRuntimeError(e)) {
                throw assertionRuntimeError(e);
            }
            throw onTimeout.apply(null, timeoutSec);
        } catch (PlaywrightException e) {
            throw onOther.apply(e, timeoutSec);
        }
    }

    /** 等待 Playwright 原生 selector 状态；超时返回 {@code false}，其它异常照常抛出。 */
    private boolean waitForSelectorStateQuietly(WaitForSelectorState state, int timeoutSec) {
        try {
            if (group) {
                boolean positive = state == WaitForSelectorState.VISIBLE
                        || state == WaitForSelectorState.ATTACHED;
                if (positive) {
                    waitForStateOn(locatorInternal().first(), selector, state, timeoutSec,
                            (e, t) -> e != null ? e : new TimeoutError(
                                    "Timeout after " + t + "s waiting for " + state + ": " + selector),
                            (e, t) -> e);
                } else {
                    waitForEmpty(timeoutSec,
                            (e, t) -> e != null ? e : new TimeoutError(
                                    "Timeout after " + t + "s waiting for " + state + ": " + selector),
                            (e, t) -> e);
                }
                return true;
            }
            waitForStateOn(locatorInternal(), selector, state, timeoutSec,
                    (e, t) -> e != null ? e : new TimeoutError(
                            "Timeout after " + t + "s waiting for " + state + ": " + selector),
                    (e, t) -> e);
            return true;
        } catch (TimeoutError e) {
            return false;
        }
    }

    private static void requirePositiveTimeout(int timeoutSec) {
        if (timeoutSec <= 0) {
            throw new IllegalArgumentException("timeoutSec must be > 0");
        }
    }

    /**
     * 判断元素当前是否可见（即时查询，不等待）。
     *
     * <p>只观察当前 DOM 状态：隐藏/不存在立即 {@code false}。需要"等它出现"时用
     * {@link #waitForVisible()} / {@link #waitForExists()}，不要用查询方法承担等待。</p>
     */
    public boolean isVisible() {
        // 组句柄：集合中有可见成员即视为可见（隐藏成员不参与判定），不会因多命中抛 strict。
        if (group) {
            return locatorInternal().visible().count() > 0;
        }
        return locatorInternal().isVisible();
    }

    /** 在指定超时内等待元素可见；超时返回 {@code false}。 */
    public boolean isVisible(int timeoutSec) {
        return waitForSelectorStateQuietly(WaitForSelectorState.VISIBLE, timeoutSec);
    }

    /** 判断元素当前是否不可见（即时查询，不等待）。 */
    public boolean isNotVisible() {
        return !isVisible();
    }

    /** 在指定超时内等待元素不可见；超时返回 {@code false}。 */
    public boolean isNotVisible(int timeoutSec) {
        return waitForSelectorStateQuietly(WaitForSelectorState.HIDDEN, timeoutSec);
    }

    /** 判断元素当前是否存在于 DOM（即时查询，不等待）。 */
    public boolean exists() {
        return locatorInternal().count() > 0;
    }

    /** 在指定超时内等待元素挂载；超时返回 {@code false}。 */
    public boolean exists(int timeoutSec) {
        return waitForSelectorStateQuietly(WaitForSelectorState.ATTACHED, timeoutSec);
    }

    /** 判断元素当前是否可用（即时查询，不等待）；不存在返回 {@code false}。 */
    public boolean isEnabled() {
        return stateNow(Locator::isEnabled);
    }

    /** 在指定超时内等待元素变为可用；超时返回 {@code false}。 */
    public boolean isEnabled(int timeoutSec) {
        return stateWithin("enabled=true",
                (assertions, timeoutMs) -> assertions.isEnabled(new LocatorAssertions.IsEnabledOptions()
                        .setEnabled(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isEnabled), timeoutSec);
    }

    /** 判断元素当前是否禁用（即时查询）；不存在返回 {@code false}，不再把"缺失"误判为禁用。 */
    public boolean isDisabled() {
        return stateNow(Locator::isDisabled);
    }

    /** 在指定超时内等待元素变为禁用；超时返回 {@code false}。 */
    public boolean isDisabled(int timeoutSec) {
        return stateWithin("disabled=true",
                (assertions, timeoutMs) -> assertions.isDisabled(
                        new LocatorAssertions.IsDisabledOptions().setTimeout(timeoutMs)),
                () -> stateNow(Locator::isDisabled), timeoutSec);
    }

    /**
     * 判断元素当前是否可点击（可见且可用，即时查询，不等待）。
     *
     * <p>不含遮挡命中测试；真正点击的 actionability 由 {@link #click()} 保证。</p>
     */
    public boolean isClickable() {
        return stateNow(PageElement::clickableProbe);
    }

    /** 在指定超时内等待元素变为可点击（可见且可用）；超时返回 {@code false}。 */
    public boolean isClickable(int timeoutSec) {
        return awaitClickable(timeoutSec, "isClickable", false);
    }

    private static boolean clickableProbe(Locator loc) {
        return loc.count() > 0 && loc.isVisible() && loc.isEnabled();
    }

    /** 判断元素当前是否可编辑（即时查询，不等待）；不存在返回 {@code false}。 */
    public boolean isEditable() {
        return stateNow(Locator::isEditable);
    }

    /** 在指定超时内等待元素变为可编辑；超时返回 {@code false}。 */
    public boolean isEditable(int timeoutSec) {
        return stateWithin("editable=true",
                (assertions, timeoutMs) -> assertions.isEditable(new LocatorAssertions.IsEditableOptions()
                        .setEditable(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isEditable), timeoutSec);
    }

    /** 判断元素当前是否被选中（即时查询，不等待）；不存在返回 {@code false}。 */
    public boolean isChecked() {
        return stateNow(Locator::isChecked);
    }

    /** 在指定超时内等待元素被选中；超时返回 {@code false}。 */
    public boolean isChecked(int timeoutSec) {
        return stateWithin("checked=true",
                (assertions, timeoutMs) -> assertions.isChecked(new LocatorAssertions.IsCheckedOptions()
                        .setChecked(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isChecked), timeoutSec);
    }

    // ==================== Text & Attribute ====================
    public String getText() {
        return executeSafely(() -> {
            String raw = locatorInternal().innerText(
                    new Locator.InnerTextOptions().setTimeout(opTimeout()));
            if (raw == null) {
                logger.warn("getText() returned null for selector: {}", selector);
                return "";
            }
            return TextNormalizer.normalize(raw);
        }, "getText");
    }

    /**
     * 获取原始文本，跳过标准化管道（性能优化：列表遍历场景避免 4 次正则）。
     */
    public String getTextRaw() {
        return executeSafely(() -> {
            String raw = locatorInternal().innerText(
                    new Locator.InnerTextOptions().setTimeout(opTimeout()));
            return raw != null ? raw : "";
        }, "getTextRaw");
    }

    public String getInnerHtml() {
        return executeSafely(() -> locatorInternal().innerHTML(
                new Locator.InnerHTMLOptions().setTimeout(opTimeout())), "getInnerHtml");
    }

    public List<String> getAllTextContents() {
        // Playwright 的 allTextContents() 没有 options 重载（无法传超时）⇒ 该调用继承上下文默认超时，
        // 是元素侧读取中唯一的例外；其余读取一律显式传 element.wait.timeout（见 opTimeout()）。
        return executeSafely(() -> locatorInternal().allTextContents(), "getAllTextContents");
    }

    public String getAttribute(String attr) {
        return executeSafely(() -> locatorInternal().getAttribute(attr,
                new Locator.GetAttributeOptions().setTimeout(opTimeout())), "getAttribute");
    }

    public String getValue() {
        return executeSafely(() -> locatorInternal().inputValue(
                new Locator.InputValueOptions().setTimeout(opTimeout())), "getValue");
    }

    // ==================== Select ====================
    public PageElement selectByValue(String value) {
        executeWithRetry(() -> {
            locatorInternal().selectOption(value, new Locator.SelectOptionOptions().setTimeout(opTimeout()));
            return true;
        }, "selectByValue");
        return this;
    }

    /**
     * 多选 select 一次性选中全部指定值。
     *
     * <p>Playwright 的 {@code selectOption(String)} 是「替换整组选中项」，链式调用
     * {@code selectByValue("A").selectByValue("B")} 只会保留 B。多值必须用
     * {@code selectOption(String...)} 重载一次下发，才能同时选中 A 与 B。
     * 供 codegen 对多选 select 录制产物使用（P1-13）。
     */
    public PageElement selectByValues(String... values) {
        executeWithRetry(() -> {
            locatorInternal().selectOption(values, new Locator.SelectOptionOptions().setTimeout(opTimeout()));
            return true;
        }, "selectByValues");
        return this;
    }

    public PageElement selectByIndex(int index) {
        executeWithRetry(() -> {
            locatorInternal().selectOption(new SelectOption().setIndex(index), new Locator.SelectOptionOptions().setTimeout(opTimeout()));
            return true;
        }, "selectByIndex");
        return this;
    }

    public PageElement selectByVisibleText(String text) {
        executeWithRetry(() -> {
            locatorInternal().selectOption(new SelectOption().setLabel(text), new Locator.SelectOptionOptions().setTimeout(opTimeout()));
            return true;
        }, "selectByVisibleText");
        return this;
    }

    // ==================== WaitFor (Full Set) ====================
    private int getDefaultTimeoutMs() {
        return PlaywrightManager.config().getElementCheckTimeout();
    }

    /**
     * 默认等待超时的「秒」值：<b>向上取整，且下限 1 秒</b>。
     *
     * <p><b>为什么需要它</b>：原实现直接以毫秒整除 1000（整数除法）。当
     * {@code playwright.element.check.timeout} 配置小于 1000ms 时得到 {@code 0}，
     * 而 Playwright 对 {@code setTimeout(0)} 的语义是<b>无限等待</b> —— 形成
     * 「配置越小反而越挂」的反直觉陷阱。此处收敛为唯一换算入口：任何不足 1 秒
     * （含 0 / 负值，配置层已做下限保护）的取值都退化为 1 秒有限等待。</p>
     */
    private int defaultTimeoutSec() {
        return Math.max(1, (int) Math.ceil(getDefaultTimeoutMs() / 1000.0));
    }

    /**
     * 元素动作（click/fill/selectOption...）单次操作的注入超时（毫秒）—— <b>与元素等待同源</b>：
     * {@code playwright.element.wait.timeout}。
     *
     * <p>2026-10-10 修正接线：原实现读 {@code playwright.element.operation.timeout}（默认 30000，
     * 且用户配置里并未声明），使动作的实际等待窗口是「元素等待时间」的 2 倍，与配置语义不符。
     * 现元素侧（动作 + 等待 + 读取）只有一个事实来源：{@code playwright.element.wait.timeout}。</p>
     */
    private double opTimeout() {
        return PlaywrightManager.config().getElementCheckTimeout();
    }

    public PageElement waitForVisible() {
        return waitForVisible(defaultTimeoutSec());
    }

    public PageElement waitForVisible(int timeoutSec) {
        return waitForState(WaitForSelectorState.VISIBLE, timeoutSec, false,
                (e, t) -> new ElementOperationException("waitForVisible", selector,
                        "Element not visible within " + t + " seconds: " + selector, e),
                (e, t) -> new ElementOperationException("waitForVisible", selector,
                        "Failed to wait for element visible: " + selector, e));
    }

    public PageElement waitForNotVisible() {
        return waitForNotVisible(defaultTimeoutSec());
    }

    public PageElement waitForNotVisible(int timeoutSec) {
        BiFunction<TimeoutError, Integer, RuntimeException> onTimeout = (e, t) -> new ElementOperationException(
                "waitForNotVisible", selector, "Element still visible after " + t + " seconds: " + selector, e);
        BiFunction<PlaywrightException, Integer, RuntimeException> onOther = (e, t) -> new ElementOperationException(
                "waitForNotVisible", selector, "Failed to wait for element hidden: " + selector, e);
        if (group) {
            waitForEmpty(timeoutSec, onTimeout, onOther);
            return this;
        }
        return waitForState(WaitForSelectorState.HIDDEN, timeoutSec, false, onTimeout, onOther);
    }

    public PageElement waitForExists() {
        return waitForExists(defaultTimeoutSec());
    }

    public PageElement waitForExists(int timeoutSec) {
        // 元素不存在用 ElementNotFoundException（语义更明确，便于上层区分"找不到"与"其它异常"）
        return waitForState(WaitForSelectorState.ATTACHED, timeoutSec, false,
                (e, t) -> new ElementNotFoundException(selector, e),
                (e, t) -> new ElementOperationException("waitForExists", selector,
                        "Failed to wait for element exists: " + selector, e));
    }

    public PageElement waitForNotExists() {
        return waitForNotExists(defaultTimeoutSec());
    }

    public PageElement waitForNotExists(int timeoutSec) {
        BiFunction<TimeoutError, Integer, RuntimeException> onTimeout = (e, t) -> new ElementOperationException(
                "waitForNotExists", selector, "Element still exists in DOM after " + t + " seconds: " + selector, e);
        BiFunction<PlaywrightException, Integer, RuntimeException> onOther = (e, t) -> new ElementOperationException(
                "waitForNotExists", selector, "Failed to wait for element detached: " + selector, e);
        if (group) {
            waitForEmpty(timeoutSec, onTimeout, onOther);
            return this;
        }
        return waitForState(WaitForSelectorState.DETACHED, timeoutSec, false, onTimeout, onOther);
    }

    public PageElement waitForClickable() {
        return waitForClickable(defaultTimeoutSec());
    }

    public PageElement waitForClickable(int timeoutSec) {
        awaitClickable(timeoutSec, "waitForClickable", true);
        return this;
    }

    public PageElement waitForEditable() {
        return waitForEditable(defaultTimeoutSec());
    }

    public PageElement waitForEditable(int timeoutSec) {
        requireState("waitForEditable", "editable=true",
                (assertions, timeoutMs) -> assertions.isEditable(new LocatorAssertions.IsEditableOptions()
                        .setEditable(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isEditable), timeoutSec);
        return this;
    }

    public PageElement waitForEnabled() {
        return waitForEnabled(defaultTimeoutSec());
    }

    public PageElement waitForEnabled(int timeoutSec) {
        requireState("waitForEnabled", "enabled=true",
                (assertions, timeoutMs) -> assertions.isEnabled(new LocatorAssertions.IsEnabledOptions()
                        .setEnabled(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isEnabled), timeoutSec);
        return this;
    }

    public PageElement waitForDisabled() {
        return waitForDisabled(defaultTimeoutSec());
    }

    public PageElement waitForDisabled(int timeoutSec) {
        requireState("waitForDisabled", "disabled=true",
                (assertions, timeoutMs) -> assertions.isDisabled(
                        new LocatorAssertions.IsDisabledOptions().setTimeout(timeoutMs)),
                () -> stateNow(Locator::isDisabled), timeoutSec);
        return this;
    }

    public PageElement waitForChecked() {
        return waitForChecked(defaultTimeoutSec());
    }

    public PageElement waitForChecked(int timeoutSec) {
        requireState("waitForChecked", "checked=true",
                (assertions, timeoutMs) -> assertions.isChecked(new LocatorAssertions.IsCheckedOptions()
                        .setChecked(true).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isChecked), timeoutSec);
        return this;
    }

    public PageElement waitForNotChecked() {
        return waitForNotChecked(defaultTimeoutSec());
    }

    public PageElement waitForNotChecked(int timeoutSec) {
        requireState("waitForNotChecked", "checked=false",
                (assertions, timeoutMs) -> assertions.isChecked(new LocatorAssertions.IsCheckedOptions()
                        .setChecked(false).setTimeout(timeoutMs)),
                () -> stateNow(Locator::isChecked), timeoutSec);
        return this;
    }

    // ==================== 导航韧性等待（抗重定向重试） ====================
    /**
     * 导航/上下文失效重试开关。DBB 首页登录后会反复路由规范化（en-US↔en-us），
     * 期间 DOM 被销毁重建，{@code locator.waitFor(state)} 会立即抛 PlaywrightException（非 TimeoutError），
     * 导致用户传入的超时预算根本未被使用就失败。开启后将在「总超时预算」内对该类异常短退避重试，吸收重定向抖动。
     * 默认开启；若需临时关闭排查，置 false 即退化为单次等待（waitForStateOnce）。
     */
    private static final boolean NAV_RETRY_ENABLED = true;
    /** 单次重试退避上限（ms），实际取 min(此值, 剩余预算/4)，确保总耗时不超过用户超时预算、不做 N×timeout 累加重试。 */
    private static final long NAV_RETRY_BACKOFF_MS = 300L;
    /** 剩余预算低于此值（ms）不再重试，避免无意义微重试。 */
    private static final long NAV_RETRY_MIN_MS = 150L;

    /** 判断异常是否由导航/执行上下文销毁引起（可重试），兼容 firefox/chromium 提示文案。 */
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

    /** 取异常首行，避免重试日志刷屏长堆栈。 */
    private static String firstLine(String msg) {
        if (msg == null) {
            return "null";
        }
        int n = msg.indexOf('\n');
        return n < 0 ? msg : msg.substring(0, n);
    }

    // ---- waitFor* 公共模板 ----

    /**
     * 基于 waitFor(state) 的等待模板（waitForVisible/NotVisible/Exists/NotExists/Clickable 共用）。
     *
     * <p><b>导航韧性</b>：Playwright 的 {@code locator.waitFor} 在页面导航 / 执行上下文销毁时会
     * <em>立即</em>抛 {@link PlaywrightException}（而非等到超时），导致 60s 预算根本未被使用就失败。
     * 本模板在「用户传入的 {@code timeoutSec} 总预算」内对导航类异常做短退避重试：
     * 单次原生等待仅消耗<em>剩余预算</em>，因此总耗时严格 ≤ timeoutSec，不会发生 N×timeout 的累加重试。
     * {@link TimeoutError}（元素在预算内从未达到期望状态）视为真实失败，立即抛出，不重试。
     *
     * @param expect     期望的状态
     * @param timeoutSec 超时秒数（作为重试总预算上限，不累加）
     * @param negate     是否取反（当前未使用，预留）
     * @param onTimeout  TimeoutError 时构造的异常（带 selector 与超时信息）
     * @param onOther    其它 PlaywrightException 时构造的异常
     */
    private PageElement waitForState(WaitForSelectorState expect, int timeoutSec, boolean negate,
            BiFunction<TimeoutError, Integer, RuntimeException> onTimeout,
            BiFunction<PlaywrightException, Integer, RuntimeException> onOther) {
        // 元素自身的等待：沿用原 selector 作为诊断标识；组句柄等待「至少一个成员」。
        return waitForStateOn(waitTarget(), selector, expect, timeoutSec, onTimeout, onOther);
    }

    /**
     * 在指定 Locator 上等待状态。元素自身与 {@code getByText} 文本定位共用这一份模板：
     * 总预算、导航韧性重试、MONITOR 结算都只有一处实现，不会因新增文本等待而分叉。
     */
    private PageElement waitForStateOn(Locator target, String targetDesc, WaitForSelectorState expect,
            int timeoutSec, BiFunction<TimeoutError, Integer, RuntimeException> onTimeout,
            BiFunction<PlaywrightException, Integer, RuntimeException> onOther) {
        if (timeoutSec <= 0) {
            throw new IllegalArgumentException("timeoutSec must be > 0");
        }
        // 全部 waitFor* 的公共入口：等待前先结算本 case 的 MONITOR 断言，避免被长等待拖住。
        MonitorAssertionCheckpoint.checkNow();
        if (!NAV_RETRY_ENABLED) {
            return waitForStateOnceOn(target, expect, timeoutSec, onTimeout, onOther);
        }
        long deadlineNanos = FrameworkClock.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        int attempts = 0;
        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - FrameworkClock.nanoTime());
            if (remainingMs <= 0) {
                throw onTimeout.apply(null, timeoutSec);
            }
            try {
                attempts++;
                target.waitFor(new Locator.WaitForOptions()
                        .setState(expect).setTimeout(remainingMs));
                return this;
            } catch (TimeoutError e) {
                throw onTimeout.apply(e, timeoutSec);
            } catch (PlaywrightException e) {
                if (isNavigationOrContextLoss(e) && remainingMs > NAV_RETRY_MIN_MS) {
                    long backoff = Math.min(NAV_RETRY_BACKOFF_MS, remainingMs / 4);
                    if (backoff > 0) {
                        // 浏览器端等待（Page.waitForTimeout），不阻塞 OS 线程；
                        // 对齐 master 分支风格，避免 Thread.sleep 占用调度线程
                        page.waitForTimeout((int) backoff);
                    }
                    logger.debug("[waitForState] nav/context loss on '{}', retry {} (remaining~={}ms): {}",
                            targetDesc, attempts, remainingMs, firstLine(e.getMessage()));
                    continue;
                }
                throw onOther.apply(e, timeoutSec);
            }
        }
    }

    /** 无重试的单次等待（NAV_RETRY_ENABLED=false 时退化路径，保持原语义）。 */
    private PageElement waitForStateOnce(WaitForSelectorState expect, int timeoutSec,
            BiFunction<TimeoutError, Integer, RuntimeException> onTimeout,
            BiFunction<PlaywrightException, Integer, RuntimeException> onOther) {
        return waitForStateOnceOn(locatorInternal(), expect, timeoutSec, onTimeout, onOther);
    }

    private PageElement waitForStateOnceOn(Locator target, WaitForSelectorState expect, int timeoutSec,
            BiFunction<TimeoutError, Integer, RuntimeException> onTimeout,
            BiFunction<PlaywrightException, Integer, RuntimeException> onOther) {
        MonitorAssertionCheckpoint.checkNow();
        try {
            target.waitFor(new Locator.WaitForOptions()
                    .setState(expect).setTimeout((long) timeoutSec * 1000));
            return this;
        } catch (TimeoutError e) {
            throw onTimeout.apply(e, timeoutSec);
        } catch (PlaywrightException e) {
            throw onOther.apply(e, timeoutSec);
        }
    }

    /**
     * 等待本元素子树内出现<b>可见</b>的指定文本。
     *
     * <p>直接用 Playwright 原生的 {@code getByText().waitFor(VISIBLE)}：auto-wait 由浏览器侧完成，
     * 框架不再自己轮询 {@code innerText}。文本匹配沿用 Playwright 语义（默认大小写不敏感子串，
     * 空白自动归一）；exact 用 {@link #waitForTextVisible(String, boolean, int)}。</p>
     *
     * <p>注意：{@code getByText} 在本元素子树内定位文本节点所属元素；若要等本元素自身
     * {@code innerText} 的精确变化，用 {@link #getText()} 配合 Step 层断言。
     * 组句柄按「至少一个匹配成员」等待，不隐式取首成员执行动作。</p>
     */
    public PageElement waitForTextVisible(String text) {
        return waitForTextVisible(text, false, defaultTimeoutSec());
    }

    public PageElement waitForTextVisible(String text, int timeoutSec) {
        return waitForTextVisible(text, false, timeoutSec);
    }

    public PageElement waitForTextVisible(String text, boolean exact) {
        return waitForTextVisible(text, exact, defaultTimeoutSec());
    }

    public PageElement waitForTextVisible(String text, boolean exact, int timeoutSec) {
        return waitForTextState(text, exact, timeoutSec, WaitForSelectorState.VISIBLE, "waitForTextVisible");
    }

    /** 等待本元素子树内存在指定文本（含不可见节点，对齐 Playwright {@code ATTACHED}）。 */
    public PageElement waitForTextExists(String text) {
        return waitForTextExists(text, false, defaultTimeoutSec());
    }

    public PageElement waitForTextExists(String text, int timeoutSec) {
        return waitForTextExists(text, false, timeoutSec);
    }

    public PageElement waitForTextExists(String text, boolean exact) {
        return waitForTextExists(text, exact, defaultTimeoutSec());
    }

    public PageElement waitForTextExists(String text, boolean exact, int timeoutSec) {
        return waitForTextState(text, exact, timeoutSec, WaitForSelectorState.ATTACHED, "waitForTextExists");
    }

    /**
     * 等待<b>本元素自身</b> innerText 命中指定文本且元素可见。
     *
     * <p>与 {@link #waitForTextVisible(String)} 的区别：后者用 {@code getByText} 在元素子树里找
     * 文本节点，本方法走 Playwright 原生断言 {@code expect(locator).toBeVisible() +
     * toHaveText()/toContainText()}（{@code useInnerText=true}），只判定该元素自己的 innerText。</p>
     *
     * <p>两次断言共享同一份总预算，超时经断言 options 下传给 Playwright 自动等待，框架侧不轮询。
     * 组句柄含多个可见成员时按单元素语义拒绝，与 {@link #waitForEnabled()} 等保持一致。</p>
     */
    public PageElement waitForText(String text) {
        return waitForText(text, false, defaultTimeoutSec());
    }

    public PageElement waitForText(String text, int timeoutSec) {
        return waitForText(text, false, timeoutSec);
    }

    public PageElement waitForText(String text, boolean exact) {
        return waitForText(text, exact, defaultTimeoutSec());
    }

    public PageElement waitForText(String text, boolean exact, int timeoutSec) {
        Objects.requireNonNull(text, "text cannot be null");
        requireSingleForStateQuery("waitForText");
        MonitorAssertionCheckpoint.checkNow();
        long timeoutMs = Math.max(1L, (long) timeoutSec * 1000L);
        long deadlineNanos = FrameworkClock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        String targetDesc = selector + " >> innerText=" + text + (exact ? " exact" : "");
        LocatorAssertions assertions = textAssertions(locatorInternal());
        try {
            assertions.isVisible(new LocatorAssertions.IsVisibleOptions().setTimeout(timeoutMs));
            long remainingMs = Math.min(timeoutMs, Math.max(timeoutMs - TimeUnit.NANOSECONDS.toMillis(
                    deadlineNanos - FrameworkClock.nanoTime()), 1L));
            if (exact) {
                assertions.hasText(text, new LocatorAssertions.HasTextOptions()
                        .setTimeout(remainingMs).setUseInnerText(true));
            } else {
                assertions.containsText(text, new LocatorAssertions.ContainsTextOptions()
                        .setTimeout(remainingMs).setUseInnerText(true));
            }
            return this;
        } catch (AssertionError e) {
            throw new ElementOperationException("waitForText", targetDesc,
                    "Element text '" + text + "' not visible within " + timeoutSec
                            + " seconds: " + targetDesc, e);
        } catch (PlaywrightException e) {
            throw new ElementOperationException("waitForText", targetDesc,
                    "Failed to wait for element text '" + text + "': " + targetDesc, e);
        }
    }

    /** Playwright 原生断言入口；单测可覆写以钉住 timeout 确实下传给 Playwright。 */
    LocatorAssertions textAssertions(Locator target) {
        return PlaywrightAssertions.assertThat(target);
    }

    /** 文本等待 = 文本定位 + 复用元素状态的 waitFor 模板（含总预算与导航韧性）。 */
    private PageElement waitForTextState(String text, boolean exact, int timeoutSec,
            WaitForSelectorState state, String op) {
        Objects.requireNonNull(text, "text cannot be null");
        Locator matched = exact
                ? locatorInternal().getByText(text, new Locator.GetByTextOptions().setExact(true))
                : locatorInternal().getByText(text);
        // 组句柄的文本等待按「至少一个匹配成员」收敛，不隐式取某个具体元素。
        Locator target = group ? matched.first() : matched;
        String targetDesc = selector + " >> text=" + text + (exact ? " exact" : "");
        String stateName = state == WaitForSelectorState.VISIBLE ? "visible" : "attached";
        return waitForStateOn(target, targetDesc, state, timeoutSec,
                (e, t) -> new ElementOperationException(op, targetDesc,
                        "Text '" + text + "' is not " + stateName + " within " + t
                                + " seconds: " + targetDesc, e),
                (e, t) -> new ElementOperationException(op, targetDesc,
                        "Failed to wait for text '" + text + "': " + targetDesc, e));
    }

    // ==================== Event & JS ====================
    public PageElement dispatchEvent(String event) {
        executeWithRetry(() -> {
            locatorInternal().dispatchEvent(event,
                    new Locator.DispatchEventOptions().setTimeout(opTimeout()));
            return true;
        }, "dispatchEvent");
        return this;
    }

    public PageElement dispatchEvent(String event, Object arg) {
        executeWithRetry(() -> {
            locatorInternal().dispatchEvent(event, arg,
                    new Locator.DispatchEventOptions().setTimeout(opTimeout()));
            return true;
        }, "dispatchEventWithArg");
        return this;
    }

    // ==================== JS 求值 / 焦点 / 触摸（收口 Playwright Locator 能力） ====================
    /**
     * 在元素上执行任意 JavaScript 表达式（T3-5 补齐全量能力，供 jsClick / 自定义断言等场景使用）。
     * 等价于 Playwright {@code Locator.evaluate}，经框架异常翻译为 {@link ElementOperationException}。
     *
     * @param expression JS 表达式（函数体或表达式；若需参数，用 {@link #evaluate(String, Object)}）
     * @return 表达式返回值（JSON 反序列化对象）
     */
    public Object evaluate(String expression) {
        try {
            // 同 jsClick：必须用 3 参重载，arg 传 null，否则 Options 会被当 arg 静默丢弃。
            return locatorInternal().evaluate(expression, (Object) null,
                    new Locator.EvaluateOptions().setTimeout(opTimeout()));
        } catch (PlaywrightException e) {
            throw new ElementOperationException("evaluate", selector,
                    "Failed to evaluate expression: " + expression, e);
        }
    }

    /** 带参数版本的 {@link #evaluate(String)}，参数 {@code arg} 在表达式中以 {@code arg} 访问。 */
    public Object evaluate(String expression, Object arg) {
        try {
            return locatorInternal().evaluate(expression, arg,
                    new Locator.EvaluateOptions().setTimeout(opTimeout()));
        } catch (PlaywrightException e) {
            throw new ElementOperationException("evaluate", selector,
                    "Failed to evaluate expression: " + expression, e);
        }
    }

    /**
     * 等待元素上 JS 表达式返回真值（Playwright 1.62 {@code Locator.waitForFunction}）。
     *
     * <p>原生方法返回 void 且选项只有 {@code setTimeout}；本门面沿用元素等待超时配置，
     * 并返回 {@code this} 以支持链式调用。
     *
     * @param expression JS 表达式（函数会被自动调用），元素作为第 1 参、{@code arg} 作为第 2 参
     * @param arg        传给表达式的参数（可为 null）
     */
    public PageElement waitForFunction(String expression, Object arg) {
        Objects.requireNonNull(expression, "expression cannot be null");
        executeWithRetry(() -> {
            locatorInternal().waitForFunction(expression, arg,
                    new Locator.WaitForFunctionOptions().setTimeout(opTimeout()));
            return true;
        }, "waitForFunction");
        return this;
    }

    /** 让元素失去焦点（对齐 Playwright {@code Locator.blur}）。 */
    public PageElement blur() {
        executeWithRetry(() -> {
            locatorInternal().blur(new Locator.BlurOptions().setTimeout(opTimeout()));
            return true;
        }, "blur");
        return this;
    }

    /** 触摸点击（对齐 Playwright {@code Locator.tap}，适用于触摸设备）。 */
    public PageElement tap() {
        executeWithRetry(() -> {
            locatorInternal().tap(new Locator.TapOptions().setTimeout(opTimeout()));
            return true;
        }, "tap");
        return this;
    }

    // ==================== 无障碍 / ARIA 快照（T3-5 补全 ariaSnapshot 能力） ====================
    /**
     * 获取元素的 ARIA 快照（对齐 Playwright {@code Locator.ariaSnapshot()}）。
     * 用于无障碍合规断言与可访问性回归检测；检索失败经框架异常翻译为 {@link ElementOperationException}。
     *
     * @return ARIA 快照文本（默认仅含“有趣”节点）
     */
    public String ariaSnapshot() {
        try {
            return locatorInternal().ariaSnapshot(
                    new Locator.AriaSnapshotOptions().setTimeout(opTimeout()));
        } catch (PlaywrightException e) {
            throw new ElementOperationException("ariaSnapshot", selector,
                    "Failed to capture ARIA snapshot", e);
        }
    }

    /** 断言本元素 aria snapshot 与期望 YAML 相符（超时沿用元素等待配置，向上取整且至少 1 秒）。 */
    public void assertMatchesAriaSnapshot(String expectedYaml) {
        assertMatchesAriaSnapshot(expectedYaml, defaultTimeoutSec());
    }

    /**
     * 断言本元素 aria snapshot 与期望 YAML 相符（显式超时秒）。
     *
     * <p>内部走 Playwright 1.65 真实方法名 {@code matchesAriaSnapshot}（不是早期文档里的
     * {@code toMatchAriaSnapshot}），断言对象只在方法内短暂持有，不对外返回。
     */
    public void assertMatchesAriaSnapshot(String expectedYaml, int timeoutSec) {
        Objects.requireNonNull(expectedYaml, "expectedYaml cannot be null");
        if (expectedYaml.isBlank()) {
            throw new IllegalArgumentException("expectedYaml cannot be blank");
        }
        requirePositiveTimeout(timeoutSec);
        MonitorAssertionCheckpoint.checkNow();
        stateAssertions(locatorInternal()).matchesAriaSnapshot(expectedYaml,
                new LocatorAssertions.MatchesAriaSnapshotOptions()
                        .setTimeout(TimeUnit.SECONDS.toMillis(timeoutSec)));
    }

    // ==================== Hover / Focus / Check / Scroll ====================
    /**
     * 将元素滚动到可视区域（使用 JS 实现）
     */
    public PageElement scrollIntoView() {
        executeWithRetry(() -> {
            // 用 Playwright 原生 scrollIntoViewIfNeeded（与 click/fill/type 等动作内部一致）：
            // 仅在元素未在视口内时才滚动，避免 scrollIntoView({block:'center'}) 的强制重排/抖动；
            // 且走 Playwright 的 actionability 超时与重试，比手搓 evaluate 更稳。
            locatorInternal().scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(opTimeout()));
            return true;
        }, "scrollIntoView");
        return this;
    }

    public PageElement hover() {
        executeWithRetry(() -> {
            locatorInternal().hover(new Locator.HoverOptions().setTimeout(opTimeout()));
            return true;
        }, "hover");
        return this;
    }

    public PageElement focus() {
        executeWithRetry(() -> {
            locatorInternal().focus(new Locator.FocusOptions().setTimeout(opTimeout()));
            return true;
        }, "focus");
        return this;
    }

    public PageElement check() {
        executeWithRetry(() -> {
            locatorInternal().check(new Locator.CheckOptions().setTimeout(opTimeout()));
            return true;
        }, "check");
        return this;
    }

    public PageElement uncheck() {
        executeWithRetry(() -> {
            locatorInternal().uncheck(new Locator.UncheckOptions().setTimeout(opTimeout()));
            return true;
        }, "uncheck");
        return this;
    }

    /**
     * 按目标状态设置勾选（对齐 page.pause 的 setChecked 语义）：
     * 当前已满足目标状态时不做任何操作，避免对已勾选元素再次 check / 已未勾选再次 uncheck
     * 可能造成的误 toggle。封装层读取 isChecked() 做幂等保护后再调用 check/uncheck。
     *
     * @param target true=勾选 / false=取消勾选
     */
    public PageElement setChecked(boolean target) {
        boolean current = isChecked();
        if (current == target)  {return this;}  // 已满足，无需操作
        executeWithRetry(() -> {
            locatorInternal().setChecked(target, new Locator.SetCheckedOptions().setTimeout(opTimeout()));
            return true;
        }, "setChecked");
        return this;
    }

    // ==================== Upload / Screenshot / Drag ====================
    /**
     * 上传文件（支持多文件）。每个路径按<b>resources 首选、用户指定兜底</b>解析：
     * 优先从 classpath（resources）查找，找到即用之；否则按用户指定的字面路径查找；
     * 二者皆不存在则抛出 {@link ElementOperationException}（含两端候选路径，便于排查）。
     * 解析后委托 Playwright {@code Locator.setInputFiles(Path[])} 完成（目标 input 需允许多选才能多传）。
     *
     * @param paths 每个文件：resources 名（如 {@code "test-data/a.pdf"}）或用户指定的真实路径
     */
    public PageElement uploadFile(String... paths) {
        Path[] pathArray = Arrays.stream(paths)
                .map(this::resolveUploadPath)
                .toArray(Path[]::new);
        executeWithRetry(() -> {
            locatorInternal().setInputFiles(pathArray, new Locator.SetInputFilesOptions().setTimeout(opTimeout()));
            return true;
        }, "uploadFile");
        return this;
    }

    /**
     * 解析单个上传文件路径：resources（classpath）首选 → 用户指定路径兜底；都不存在抛明确异常。
     *
     * @param raw 原始路径（resources 名或用户指定路径）
     * @return 解析后的真实文件路径
     * @throws ElementOperationException 两端均未找到
     */
    private Path resolveUploadPath(String raw) {
        // 1) resources 首选：从 classpath 解析（classpath 资源名恒用 '/'，先归一化分隔符与首部斜杠以跨系统）
        String normalized = raw.replace('\\', '/');
        String cp = normalized.startsWith("/") ? normalized.substring(1) : normalized;
        URL res = Thread.currentThread().getContextClassLoader().getResource(cp);
        if (res != null) {
            if ("file".equals(res.getProtocol())) {
                try {
                    Path p = Paths.get(res.toURI());
                    if (Files.exists(p)) {
                        logger.debug("[upload] found in resources (classpath:/{}): {}", cp, p);
                        return p;
                    }
                } catch (URISyntaxException e) {
                    logger.debug("[upload] resources path conversion failed, falling back to user-specified path: {}", e.toString());
                }
            } else {
                // jar 内资源无真实文件路径，无法交 Playwright；跳过，继续尝试用户指定路径
                logger.debug("[upload] resources hit but inside jar (classpath:/{}), unusable; falling back to user-specified path", cp);
            }
        }
        // 2) 用户指定路径兜底（按当前系统分隔符归一化，跨系统兼容：Windows 下 '/'→'\'，其余系统保持原样）
        Path userPath = Paths.get(normalizeOsSeparators(raw));
        if (Files.exists(userPath)) {
            logger.debug("[upload] found at user-specified path: {}", userPath.toAbsolutePath());
            return userPath;
        }
        // 3) 两端皆不存在
        throw new ElementOperationException("uploadFile", selector,
                "Upload file not found: neither in resources (classpath:/" + cp + ") nor at user-specified path ["
                        + userPath.toAbsolutePath() + "]. Check the resource name or pass a correct absolute/relative path.");
    }

    /**
     * 按当前系统分隔符归一化路径字符串，跨系统兼容。
     * Windows 下统一为反斜杠（'/'→'\'）；其余系统（'/' 即为本系统分隔符）保持原样，
     * 避免把字面反斜杠误当作分隔符改坏路径。
     *
     * @param raw 原始路径
     * @return 归一化后的路径字符串
     */
    private static String normalizeOsSeparators(String raw) {
        if (File.separatorChar == '\\') {
            return raw.replace('/', '\\');
        }
        return raw;
    }

    public byte[] screenshot() {
        try {
            return locatorInternal().screenshot(
                    new Locator.ScreenshotOptions().setTimeout(opTimeout()));
        } catch (PlaywrightException e) {
            logger.error("screenshot failed: {}", selector, e);
            return null;
        }
    }

    public PageElement dragTo(PageElement target) {
        executeWithRetry(() -> {
            locatorInternal().dragTo(target.locatorInternal(), new Locator.DragToOptions().setTimeout(opTimeout()));
            return true;
        }, "dragTo");
        return this;
    }

    /**
     * 向本元素投放剪贴板类数据（Playwright 1.60 {@code Locator.drop} 的 data 形式）。
     *
     * <p>内部构造 {@code DropPayload} 并只填 data；公开签名无 Playwright 类型。
     *
     * @param mimeType MIME 类型（如 {@code text/plain} / {@code text/uri-list}）
     * @param data     对应内容
     */
    public PageElement dropData(String mimeType, String data) {
        Objects.requireNonNull(mimeType, "mimeType cannot be null");
        Objects.requireNonNull(data, "data cannot be null");
        DropPayload payload = new DropPayload().setData(Map.of(mimeType, data));
        executeWithRetry(() -> {
            locatorInternal().drop(payload, new Locator.DropOptions().setTimeout(opTimeout()));
            return true;
        }, "dropData");
        return this;
    }

    /**
     * 向本元素投放文件（Playwright 1.60 {@code Locator.drop} 的 files 形式）。
     *
     * <p>{@code files} 是 Playwright 接受的文件路径或内存 buffer 对象；本门面以 {@code Object} 承接，
     * 不把 {@code DropPayload} 暴露到公开签名。
     */
    public PageElement dropFile(Object files) {
        DropPayload payload = new DropPayload().setFiles(Objects.requireNonNull(files, "files cannot be null"));
        executeWithRetry(() -> {
            locatorInternal().drop(payload, new Locator.DropOptions().setTimeout(opTimeout()));
            return true;
        }, "dropFile");
        return this;
    }

    // ==================== Utils ====================

    /**
     * 仅校验 Locator 语法/可解析性（不表示元素存在，count=0 也算 true）。
     * 与 exists() 区分：exists() 关注“是否有匹配元素”，本方法关注“定位器是否合法可用”。
     * 页面/上下文关闭与导航上下文失效属于真实运行错误，按原异常抛出，不降级为 false。
     */
    public boolean isParsable() {
        try {
            locatorInternal().count();
            return true;
        } catch (PlaywrightException e) {
            String message = e.getMessage();
            if (isNavigationOrContextLoss(e) || (message != null && message.contains("has been closed"))) {
                throw e;
            }
            return false;
        }
    }

    /**
     * 安全获取元素边界框。Playwright 的 boundingBox() 自带自动等待（元素可见+稳定），
     * 不需要额外调用 waitForVisible()。
     * 元素不可见/未挂载时返回 null 而非抛异常（与 "Safe" 语义一致，便于调用方优雅降级）。
     */
    public ElementRect getBoundingBoxSafe() {
        try {
            com.microsoft.playwright.options.BoundingBox box = locatorInternal().boundingBox(
                    new Locator.BoundingBoxOptions().setTimeout(opTimeout()));
            return box == null ? null : new ElementRect(box.x, box.y, box.width, box.height);
        } catch (PlaywrightException e) {
            logger.warn("getBoundingBoxSafe failed for {}: {}", selector, e.getMessage());
            return null;
        }
    }

    /**
     * 匹配元素数量。定位器无法解析时抛 {@link ElementOperationException}，消息带完整
     * {@link #describeLocator()}（含 via:getByXxx / dynamic / frame），便于从异常直接看出是哪个定位策略失败。
     */
    public int count() {
        try {
            return locatorInternal().count();
        } catch (RuntimeException e) {
            throw new ElementOperationException("count", describeLocator(),
                    "count() failed on " + describeLocator() + ": " + e.getMessage(), e);
        }
    }

    // ==================== Child Element ====================
    /**
     * 基于当前元素的 Locator 创建子元素定位器。
     * 使用 Playwright Locator.locator() 链式定位，而非字符串拼接 ">>"，
     * 避免无限嵌套导致的选择器过长/解析错误。
     */
    public PageElement child(String childSelector) {
        Objects.requireNonNull(childSelector, "childSelector must not be null");
        String clean = childSelector.trim();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("childSelector must not be blank");
        }
        // 以「父级 PageElement」为定位基准：子元素经父级真实 Locator.locator() 下钻；
        // 父级 Locator 已包含 iframe/shadow 解析结果，故其上下文天然被继承。
        return new ChildPageElement(this, clean);
    }

    public PageElement child(String childSelector, int index) {
        // 委托 child(String) + nth(int)，单一事实来源，避免重复拼选择器字符串
        return child(childSelector).nth(index);
    }

    /**
     * 内部类：通过 Locator.locator() 实现嵌套定位，避免选择器字符串无限拼接。
     */
    private static final class ChildPageElement extends PageElement {
        /** 父级元素：定位唯一事实来源（其 locatorInternal 已含 iframe/shadow 解析）。 */
        private final PageElement parent;
        private final String childSelector;

        ChildPageElement(PageElement parent, String childSelector) {
            // 父类 selector 仅作标识/日志用途：真实定位由 locatorInternal() 覆写（父级 Locator 链式下钻）。
            super("parent[" + parent.getSelector() + "] >> child[" + childSelector + "]",
                    parent.getPage(), parent.frameSegs);
            this.parent = parent;
            this.childSelector = childSelector;
        }

        @Override
        public String getSelector() {
            // 返回描述性字符串（与 locatorInternal 的嵌套定位行为一致）
            return "parent[" + parent.getSelector() + "] >> child[" + childSelector + "]";
        }

        @Override
        protected Locator locatorInternal() {
            // 关键：取「父级真实 Locator」（由父级自行解析 shadow/iframe/动态供应商），
            // 再在父级作用域内用 Locator.locator() 下钻到子元素。
            // 旧实现把展示串 "parent[X] >> child[Y]" 当选择器解析（X/Y 并非真实选择器）→ 恒 0 元素（静默空）。
            return parent.locatorInternal().locator(childSelector);
        }
    }

    /**
     * 静态定位诊断串：<b>不查询 DOM、零副作用</b>，供 IDE 调试（Ctrl+U 求值字段）与异常诊断共用。
     *
     * <p>此前 {@code toString()} 只有 {@code PageElement[role=...]}，调试时求值字段看不出
     * 究竟走 getByRole 还是 getByText；现在把定位模式一并写死在串里：
     * <ul>
     *   <li>{@code {dynamic}}：角色/NLS 动态供应商（语言切换/Page 重建后自动重解析）；</li>
     *   <li>{@code {css}}：常量 CSS 选择器（{@code @Element} 路径）；</li>
     *   <li>{@code {child}}：子元素链式定位；</li>
     *   <li>{@code {frame:...}}：iframe 嵌套路径。</li>
     * </ul>
     * 其中 {@code [via:getByXxx]} 由 {@code RoleElementBinder} 写入 selector，故本串可见实际 Playwright API。
     */
    public String describeLocator() {
        StringBuilder sb = new StringBuilder(selector);
        if (locatorSupplier != null) {
            sb.append(" {dynamic}");
        } else if (!selector.contains("[via:")) {
            sb.append(" {css}");
        }
        if (this instanceof ChildPageElement) {
            sb.append(" {child}");
        }
        if (frameSegs != null && !frameSegs.isEmpty()) {
            sb.append(" {frame:").append(String.join(">", frameSegs)).append("}");
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "PageElement[" + describeLocator() + "]";
    }
}