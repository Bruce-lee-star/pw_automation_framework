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
        assertTrue("框架序号规则", js.contains("^(?:ember|ext-gen|gwt-"));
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

    /**
     * {@code RAND_RE} 被 {@code attrValueSegments} 直接 {@code split}：一旦带捕获组，匹配片段本身会混进
     * 切分结果，导致 op 判成 {@code ^=/$=} 错位（框架生成 id 会产出 {@code [id*="mat-input"]} 这种伪值）。
     */
    @Test
    public void randRegexStaysCaptureFreeAndCoversBareRadixSuffix() {
        String js = LocatorCoreScript.inject();

        assertFalse("RAND_RE 不得含捕获组", js.contains("^(ember|ext-gen|gwt-"));
        assertTrue("框架前缀必须写成非捕获组", js.contains("^(?:ember|ext-gen|gwt-"));
        assertFalse("css/sc 前缀不得含捕获组", js.contains("|^(css|sc)-[a-z0-9]{4,}$|"));
        assertTrue("css/sc 必须写成非捕获组", js.contains("^(?:css|sc)-[a-z0-9]{4,}$"));
        assertTrue("_R_ 随机段允许没有尾随下划线", js.contains("_R_[A-Za-z0-9]{4,}|:r"));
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

    /**
     * 拾取快照必须是模块级单份实现，且每个录入入口都要先丢过期计数。
     *
     * <p>快照/帧路径原先定义在 {@code recorder.start()} 内部：hover 结算的 setTimeout 回调在
     * start() 之外执行，取不到那两个函数；把同一份定义再抄一份到模块级又会导致同作用域重复
     * 声明（后者静默覆盖前者，两份实现一旦漂移就是「同一元素两个 framePath」）。故这里锁死
     * 「只允许一处定义」，并锁住入口集合，避免日后新增入口（右键/键盘/拖拽/停留）继续读到
     * 上一事件的命中数。
     */
    @Test
    public void pickSnapshotIsModuleScopedAndEveryEntryResetsCounts() {
        String js = LocatorCoreScript.inject();
        assertEquals("framePathOf 只允许一处定义", 1, count(js, "function framePathOf("));
        assertEquals("eventUrlOf 只允许一处定义", 1, count(js, "function eventUrlOf("));
        assertTrue("快照必须带结构指纹", js.contains("function structureFingerprint("));
        assertTrue("缓存命中时必须重算组提示", js.contains("cached.list = null;"));
        assertTrue("录入入口统一走 beginPick", count(js, "beginPick();") >= 7);
        assertEquals("清缓存只允许在 beginPick 内出现一次", 1,
                count(js, "__CODEGEN_CLEAR_COUNT_CACHE__();"));
    }

    /**
     * hover 轻量路径的序号必须是「同标签」序号。
     *
     * <p>{@code :nth-of-type} 数的是 tag 相同的兄弟。用全体元素兄弟序号会产出
     * {@code body:nth-of-type(2)}（{@code head} 占掉 1）——该选择器恒 0 命中，而这条路径随后既用于
     * {@code elementBySelector} 解析（hover 细定位），又作为 hover verdict 与点击对齐的身份键：
     * 解析失败 ⇒ 预览永远停在粗路径、点击永远取不到悬浮裁决。
     */
    @Test
    public void hoverPathUsesNthOfTypeSemantics() {
        String js = LocatorCoreScript.inject();
        assertFalse("不得再用全体元素兄弟序号冒充 nth-of-type",
                js.contains("while (s.previousElementSibling) { idx++; s = s.previousElementSibling; }"));
        assertTrue("必须按同标签兄弟计数",
                js.contains("if ((s.tagName || '').toLowerCase() === tag) {"));
        assertTrue("同标签唯一层省略序号（html/head/body 与独占层）",
                js.contains("total > 1 ? tag + ':nth-of-type(' + k + ')' : tag"));
    }

    /**
     * 悬浮预览的身份路径优先用「稳定且唯一」的 id / name，且必须当场校验唯一。
     *
     * <p>这条字符串有两个用途：预览文本、`elementBySelector` 的解析输入。命中多个就会解析到
     * 「第一个同名元素」（典型是移动端/桌面端两套表单副本），所以非唯一时宁可退回 tag 路径。
     * 动态 id（{@code :r1:} / {@code mat-input-3}）每次渲染都可能变，写进身份键会让点击取不到悬浮裁决。
     */
    @Test
    public void hoverIdentityPrefersStableUniqueAttribute() {
        String js = LocatorCoreScript.inject();
        assertTrue("必须有身份选择器助手", js.contains("function stableIdentitySelOf(el)"));
        assertTrue("id 必须先过稳定性判据", js.contains("id.length <= 60 && !isDynamicId(id)"));
        assertTrue("id 必须当场校验唯一", js.contains("if (singletonMatch(byId, el)) return byId;"));
        assertTrue("name 作为次选", js.contains("if (singletonMatch(byName, el)) return byName;"));
        assertTrue("身份选择器必须先于结构路径尝试",
                js.contains("var identity = stableIdentitySelOf(el);"));
        assertTrue("唯一性校验必须是「恰好命中该元素」",
                js.contains("return all.length === 1 && all[0] === el;"));
    }

    /**
     * 预览提示条必须整体落在元素框外，且粗预览要和最终 locator 可区分。
     *
     * <p>旧版把 locator 行放在高亮框内（{@code top:2px}），直接盖住目标输入框的文字、按钮文案——
     * 拾取时看不到自己要点的内容，也容易被误认为「元素点不到」。
     */
    @Test
    public void locatorTipNeverCoversThePickedElement() {
        String js = LocatorCoreScript.inject();
        assertTrue("必须有统一的提示条摆放函数", js.contains("function hlPlaceTips(label, hint, r)"));
        assertTrue("两行都按元素高度偏移（框外）",
                js.contains("var labelTop = below ? (r.height + 2) : -(HL_TIP_LABEL_H + 2);"));
        assertFalse("locator 行不得再压在元素内部",
                js.contains("left:0;top:2px;background:rgba(17,24,39,.94)"));
        assertTrue("粗预览必须标记 pending", js.contains("hint.setAttribute('data-pending', pending ? '1' : '0');"));
        assertTrue("pending 时降不透明度", js.contains("hint.style.opacity = pending ? '0.6' : '1';"));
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
