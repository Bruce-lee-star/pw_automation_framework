package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 脚本装配（{@code locator-core.js} + 两端模板）的结构契约。
 *
 * <p>拼接失败的表现是「脚本静默不执行、拾取与录制全无反应」，比逻辑错误更难定位，
 * 因此这里把「占位符已替换、核心函数只出现一次、关键入口存在」固化成断言。
 */
public class LocatorCoreScriptTest {

    private static final String[] INJECT_MARKERS = {
            "function roleOf(",
            "function descendantAnchorsOf(",
            "function bestAnchorSeg(",
            "function anchorSegsOf(",
            "function attrAnchorPriority(",
            "window.addEventListener('click'",
            "window.addEventListener('contextmenu'",
            "window.__CODEGEN__"
    };

    private static final String[] CDP_MARKERS = {
            "function roleOf(",
            "function descendantAnchorsOf(",
            "function factsOf(",
            "function ancestorChain("
    };

    @Test
    public void injectScriptIsFullyAssembled() {
        String js = LocatorCoreScript.inject();
        assertFalse("占位符必须被替换", js.contains(LocatorCoreScript.PLACEHOLDER));
        for (String marker : INJECT_MARKERS) {
            assertTrue("注入脚本缺少：" + marker, js.contains(marker));
        }
        assertEquals("核心函数不得重复注入", 1, count(js, "function roleOf("));
    }

    @Test
    public void cdpScriptIsFullyAssembled() {
        String js = LocatorCoreScript.cdp();
        assertFalse("占位符必须被替换", js.contains(LocatorCoreScript.PLACEHOLDER));
        assertTrue("CDP 脚本必须是自包含函数表达式", js.trim().startsWith("function"));
        for (String marker : CDP_MARKERS) {
            assertTrue("CDP 脚本缺少：" + marker, js.contains(marker));
        }
        assertEquals("核心函数不得重复注入", 1, count(js, "function roleOf("));
    }

    /** 滚动动作已停用：注入脚本不得再上报 scroll，也不得保留滚动聚合状态。 */
    @Test
    public void scrollRecorderIsRemoved() {
        String js = LocatorCoreScript.inject();
        assertFalse("不得再上报 scroll 动作", js.contains("type: 'scroll'"));
        assertFalse("不得再保留滚动聚合状态", js.contains("var __scrollAcc"));
        assertFalse("不得再保留滚动位置缓存", js.contains("var __scrollLastPos"));
    }

    /** 动态值规则必须与 Java SelectorStability 覆盖同一批类别。 */
    @Test
    public void dynamicValueRulesMatchJavaCategories() {
        String js = LocatorCoreScript.inject();
        assertTrue("UUID 规则", js.contains("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        assertTrue("日期规则", js.contains("^\\d{4}[-_]\\d{1,2}[-_]\\d{1,2}"));
        assertTrue("版本规则", js.contains("v?\\d+\\.\\d+\\.\\d+"));
        assertTrue("框架序号规则", js.contains("^(ember|ext-gen|gwt-"));
        assertTrue("leet hex 规则", js.contains("[0-9a-fo]{6,}"));
        assertTrue("高熵阈值必须升到 12", js.contains("[A-Za-z0-9]{12,}"));
        assertFalse("不得保留 8 位高熵阈值", js.contains("[A-Za-z0-9]{8,}"));
    }

    /** 动态属性值片段必须是真实连续文本，不能把非连续片段拼成零命中伪值。 */
    @Test
    public void dynamicAttributeSegmentsAreContiguous() {
        String js = LocatorCoreScript.inject();
        assertTrue("按随机段切分", js.contains("var parts = v.split(rand);"));
        assertFalse("不得把非连续片段拼成伪值",
                js.contains("var core = parts.join(' ').replace(/\\s+/g, ' ').trim();"));
        assertTrue("逐段生成真实匹配符",
                js.contains("var op = i === 0 ? '^=' : (i === parts.length - 1 ? '$=' : '*=')"));
    }

    /** 选择器生成的热路径必须按事件缓存 DOM 计数、单层段和祖先链。 */
    @Test
    public void locatorCoreCachesEventScopedDomWork() {
        String js = LocatorCoreScript.inject();
        assertTrue("可见计数缓存", js.contains("__CODEGEN_VISIBLE_COUNT_CACHE__"));
        assertTrue("单层段缓存", js.contains("__CODEGEN_SEG_CACHE__"));
        assertTrue("祖先链缓存", js.contains("__CODEGEN_ANCESTOR_CACHE__"));
        assertTrue("祖先链按深度命中",
                js.contains("if (byDepth && byDepth[maxDepth]) return byDepth[maxDepth];"));
        assertTrue("事件开始时统一丢弃缓存",
                js.contains("__CODEGEN_SEG_CACHE__ = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;"));
    }

    /** 滚动只更新高亮框，不得重复发 hover 触发 Java/CDP 计算。 */
    @Test
    public void scrollOnlyRepositionsHighlight() {
        String js = LocatorCoreScript.inject();
        assertTrue("必须有纯重定位函数", js.contains("function hlReposition()"));
        assertTrue("滚动走纯重定位", js.contains("if (hlCurrent) hlReposition();"));
        assertFalse("滚动不得再走完整 hover 派发",
                js.contains("if (hlCurrent) hlSchedule(hlCurrent)"));
    }

    /** 语义控件不得退化成通用 fill，select 也不得先落 click 再落 fill。 */
    @Test
    public void semanticControlsUseSingleActionPath() {
        String js = LocatorCoreScript.inject();
        assertTrue("click 不得录 select 的展开动作",
                js.contains("target.tagName === 'SELECT'"));
        assertTrue("input 必须排除语义控件",
                js.contains("tag === 'SELECT' || kind === 'checkbox' || kind === 'radio'"));
        assertTrue("change 也必须排除 color/range",
                js.contains("kind === 'radio' || kind === 'color' || kind === 'range'"));
        assertTrue("file 仍保留独立语义", js.contains("semantic = 'file'"));
    }

    /** 状态栏不得吞掉视口顶部的页面点击，按钮自身仍须可点。 */
    @Test
    public void statusBarDoesNotBlockPageClicks() {
        String js = LocatorCoreScript.inject();
        assertTrue("状态栏必须 pointer-events:none",
                js.contains("+ 'pointer-events:none;display:flex;align-items:center;"));
        assertTrue("状态栏按钮必须单独恢复 pointer-events:auto",
                js.contains("'cursor:pointer;pointer-events:auto;border:1px solid #374151;"));
    }

    /** P1-11：非输入元素上的空格与单字母按键必须能录到；输入框仍由 input 承载。 */
    @Test
    public void keyboardRecorderCoversSpaceAndLettersOutsideInputs() {
        String js = LocatorCoreScript.inject();
        assertTrue("单字母必须纳入非输入元素按键白名单",
                js.contains("/^[0-9a-zA-Z]$/.test(ev.key)"));
        assertTrue("空格键必须映射为 Playwright 的 Space",
                js.contains("ev.key === ' '"));
        assertTrue(js.contains("(ev.key === ' ') ? 'Space' : ev.key"));
        assertFalse("输入框仍由 input 承载，不应 duplicative 上报",
                js.contains("if (isInput) key = ev.key;"));
    }

    /** 核心只保留一份：两端产物都必须包含同一个「判据函数」的实现，不允许任一侧私自另存。 */
    @Test
    public void bothSidesShareTheSameCore() {
        String inject = LocatorCoreScript.inject();
        String cdp = LocatorCoreScript.cdp();
        assertTrue(inject.contains("function isStateAnchorSeg("));
        assertTrue(cdp.contains("function isStateAnchorSeg("));
        assertTrue(inject.contains("var RAND_RE ="));
        assertTrue(cdp.contains("var RAND_RE ="));
    }

    /** 歧义场景必须在页面侧预计算作用域 CSS，供生成侧在 role 多命中时自动收敛。 */
    @Test
    public void scopedCssIsComputedOnBothSides() {
        String inject = LocatorCoreScript.inject();
        String cdp = LocatorCoreScript.cdp();
        for (String js : new String[]{inject, cdp}) {
            assertTrue("必须有活动覆盖层识别", js.contains("function activeOverlaySeg("));
            assertTrue("必须有作用域 CSS 计算", js.contains("function scopedCssSel("));
            assertTrue("事实必须携带作用域 CSS", js.contains("scopedCssSelector: scopedCssSel("));
        }
    }

    /** a[href] 必须走资源锚点（去语言段的文件名），避免退化成脆弱的 nth-of-type；SPA 路由仍被过滤。 */
    @Test
    public void linkHrefUsesLocaleNeutralResourceAnchor() {
        String js = LocatorCoreScript.inject();
        assertTrue("a[href] 必须纳入资源 URL 锚点池", js.contains("a: ['href']"));
        assertTrue("必须有语言段归一", js.contains("function srcLocaleNeutralPrefix("));
        assertTrue("SPA/JS 协议必须被 resourceUrlTail 过滤",
                js.contains("/^(javascript:|#|mailto:|tel:|data:|blob:)/i.test(s)"));
    }

    @Test
    public void assembleFailsFastOnMissingPlaceholder() {
        expectIse(() -> LocatorCoreScript.assemble("t", "no placeholder here", "x", new String[]{}));
    }

    @Test
    public void assembleFailsFastOnDuplicatePlaceholder() {
        String tpl = "a" + LocatorCoreScript.PLACEHOLDER + "b" + LocatorCoreScript.PLACEHOLDER;
        expectIse(() -> LocatorCoreScript.assemble("t", tpl, "x", new String[]{}));
    }

    @Test
    public void assembleFailsFastWhenMarkerMissing() {
        String tpl = "a" + LocatorCoreScript.PLACEHOLDER + "b";
        expectIse(() -> LocatorCoreScript.assemble("t", tpl, "core", new String[]{"function roleOf("}));
    }

    private static void expectIse(Runnable action) {
        try {
            action.run();
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // 预期：装配失败必须显式抛出，绝不能静默产出空脚本
        }
    }

    /** 综合选择器测试页必须覆盖 role/CSS/动态值/孪生/隐藏/列表/frame/shadow/原生事件。 */
    @Test
    public void selectorPlaygroundCoversLocatorRegressionCases() throws Exception {
        String html = Files.readString(Path.of(
                "src/test/resources/codegen/selector-playground.html"));

        String[] markers = {
                "data-testid=\"stable-id-btn\"", "data-testid=\"css-escape-btn\"",
                "data-testid=\"role-button\"", "data-testid=\"icon-save\"",
                "data-testid=\"twin-continue-a\"", "data-testid=\"twin-continue-b\"",
                "data-testid=\"hidden-duplicate-submit\"", "data-testid=\"visible-submit\"",
                "data-testid=\"user-name\"", "data-testid=\"single-select\"",
                "data-testid=\"account-edit-3\"", "data-testid='frame-save'",
                "data-testid=\"shadow-save\"", "data-testid=\"weak-btn-1\"",
                "data-testid=\"alert-trigger\"", "data-testid=\"download-trigger\"",
                "data-testid=\"drag-source\"", "data-testid=\"hover-target\"",
                "data-testid=\"dup-block-display-none\"", "data-testid=\"dup-block-visible\"",
                "data-testid=\"dup-structure-action\"", "data-testid=\"toggle-hidden-twins\""
        };
        for (String marker : markers) {
            assertTrue("测试页缺少场景: " + marker, html.contains(marker));
        }
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + needle.length());
        }
        return n;
    }
}
