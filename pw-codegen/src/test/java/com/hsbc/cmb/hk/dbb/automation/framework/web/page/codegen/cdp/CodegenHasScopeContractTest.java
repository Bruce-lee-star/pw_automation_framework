package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.LocatorCoreScript;
import org.junit.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code :has()} 作用域的数据契约：注入脚本与 CDP 自包含函数是两份独立维护的 JS，
 * 任一端漏采 {@code childAnchors}，「结构+文案都相同」的双胞胎就又退回绝对 XPath。
 *
 * <p>同时锁住「生成侧绝不使用 Playwright 专有伪类」：该伪类仅 Playwright locator 支持，
 * 原生 {@code document.querySelector/All} 不识别（会抛 SyntaxError），生成侧一旦出现就红。
 */
public class CodegenHasScopeContractTest {

    @Test
    public void injectedFactsCollectDescendantAnchors() throws Exception {
        String js = LocatorCoreScript.inject();
        assertTrue("注入脚本必须采集后代锚点", js.contains("function descendantAnchorsOf("));
        assertTrue("祖先事实必须带 childAnchors", js.contains("childAnchors: descendantAnchorsOf("));
        assertTrue("生成侧不得使用 Playwright 专有伪类别名", !js.contains(":visible"));
    }

    @Test
    public void cdpFactsCollectTheSameAnchors() throws Exception {
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String js = (String) f.get(null);

        assertTrue("CDP 函数必须采集后代锚点", js.contains("function descendantAnchorsOf("));
        assertTrue("CDP 祖先事实必须带 childAnchors", js.contains("childAnchors: descendantAnchorsOf("));
        assertTrue("生成侧不得使用 Playwright 专有伪类别名", !js.contains(":visible"));
    }

    /**
     * 2026-11-17 作用域收窄三项的<b>双端契约</b>：注入脚本与 CDP 自包含函数各维护一份 JS，
     * 只改一端等于没改（实际拾取走 CDP 端，只改注入脚本时产物完全不变）。
     *
     * <p>① 祖先事实必须带 {@code className}——Java 侧据此生成 {@code .page:has(标题)} 作用域头；
     * 无此项时只剩裸 tag 头（{@code div:has(标题)} 命中 html/body 等所有祖先层，必然多命中）。
     * <p>② 父级锚点必须<b>排除目标子树</b>——否则父谓词与子谓词同指目标内部（零区分度、白占额度）。
     * <p>③ 状态型锚点 {@code [style=""]}（属性存在且为空）必须两端同口径采集，否则「激活页」兜底缺失。
     */
    @Test
    public void scopeHeadFactsAndStateAnchorAreSyncedAcrossBothJsCopies() throws Exception {
        String inject = LocatorCoreScript.inject();
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);

        String classNameLine = "className: (typeof n.className === 'string') ? n.className : ''";
        assertTrue("注入脚本：祖先事实必须带 className", inject.contains(classNameLine));
        assertTrue("CDP 函数：祖先事实必须带 className", cdp.contains(classNameLine));

        assertTrue("注入脚本：父级锚点必须排除目标子树",
                inject.contains("descendantAnchorsOf(n, 6, 6, target)"));
        assertTrue("CDP 函数：父级锚点必须排除目标子树",
                cdp.contains("descendantAnchorsOf(n, 6, 6, target)"));

        assertTrue("注入脚本：祖先链必须把目标传给 ancestorFacts",
                inject.contains("ancestorFacts(p, last, el)"));
        assertTrue("CDP 函数：祖先链必须把目标传给 ancestorFacts",
                cdp.contains("ancestorFacts(p, last, el)"));

        // 状态型锚点已从「[style=""] 单点特判」泛化为「一类判据」：两端都必须走 isStateAnchorSeg，
        // 且空值 style 仍必须留在状态锚点池里（否则单页应用用 style="" 标记的激活页会丢锚点）。
        assertTrue("注入脚本：状态型锚点必须由 isStateAnchorSeg 统一判定",
                inject.contains("isStateAnchorSeg("));
        assertTrue("CDP 函数：状态型锚点必须由 isStateAnchorSeg 统一判定",
                cdp.contains("isStateAnchorSeg("));
        assertTrue("注入脚本：空值 style 必须进状态锚点池", inject.contains("'style': 1"));
        assertTrue("CDP 函数：空值 style 必须进状态锚点池", cdp.contains("'style': 1"));
    }

    /**
     * 2026-11-14 两项加固的<b>双端契约</b>（注入脚本 + CDP 自包含函数必须同步，改一处漏另一处即红）：
     *
     * <p>① <b>目标自身</b>也要采集 {@code childAnchors}。此前只有祖先采集，Java 侧
     * {@code self.childAnchors} 恒为空 ⇒ 无法生成 {@code button:has([data-i18n="x"])} 短形式，
     * 「自身无属性、内部有唯一语义锚点」的按钮只能退化成按 div 序号拼的结构链。
     * <p>② 结构链分支必须做<b>零命中即作废</b>：语法合法但匹配 0 个元素的链（典型如
     * {@code … > div:nth-of-type(3) button} 而父级直接子元素其实是 {@code button}）绝不能写进
     * {@code cssSelector}——回放必然等不到元素，交给带唯一性校验的 XPath / role 兜底更好。
     */
    @Test
    public void selfFactsCarryAnchors_andZeroMatchChainsAreDropped() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue("注入脚本：目标自身必须采集 childAnchors",
                inject.contains("childAnchors: descendantAnchorsOf(el, 3, 6)"));
        assertTrue("注入脚本：结构链必须做零命中校验", inject.contains("totalCount(pathSel) <= 0"));

        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);
        assertTrue("CDP 函数：目标自身必须采集 childAnchors",
                cdp.contains("childAnchors: descendantAnchorsOf(x, 3, 6)"));
        assertTrue("CDP 函数：结构链必须做零命中校验", cdp.contains("totalCount(pathSel) <= 0"));
    }

    /**
     * 框架自绘 UI（被测页内控制条 / 高亮框）必须从录制与拾取中排除。
     *
     * <p>缺陷现场：控制条按钮就在被测页 DOM 里，而录制监听在 window <b>捕获</b>层，先于按钮
     * onclick 执行 ⇒ 「点暂停」这一下会被当成业务点击上报，此刻 Java 侧 {@code pickOn} 仍为 true，
     * 于是暂停按钮自己被拾取进面板（停止 / 继续按钮同理）。
     *
     * <p>本测试锁三件事：① 判定助手存在；② 两个自绘容器都打了 {@code data-codegen-ui} 标记；
     * ③ 五个录制入口（click / input / change / keydown / dragstart）都真的守卫了。
     */
    @Test
    public void codegenOwnUi_isExcludedFromRecordingAndPick() throws Exception {
        String js = LocatorCoreScript.inject();

        assertTrue("必须存在框架 UI 判定助手", js.contains("function isCodegenUi(node)"));
        assertTrue("高亮框必须打 data-codegen-ui 标记",
                js.contains("d.setAttribute('data-codegen-ui', '1')"));
        assertTrue("控制条必须打 data-codegen-ui 标记",
                js.contains("bar.setAttribute('data-codegen-ui', '1')"));

        assertTrue("click 监听必须守卫", js.contains("if (isCodegenUi(target)) return;"));
        assertEquals("input / change / keydown / dragstart 四个监听都要守卫",
                4, occurrences(js, "if (isCodegenUi(ev.target)) return;"));
        assertEquals("悬停高亮也要跳过框架 UI 且撤销待发的 hoverAction", 1,
                occurrences(js, "if (isCodegenUi(el)) { hlCancelHoverAction(); return; }"));
    }

    /**
     * 图片 {@code src} 的语言变体归一化：两份 JS 都必须把 {@code xxx_EN.png} 变成
     * {@code img[src*="xxx"]}，否则切换语言（EN→ZH/TC）后整条定位失效。
     */
    @Test
    public void localizedImgSrcIsNormalizedOnBothJsCopies() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue("注入脚本：必须有语言段归一化助手",
                inject.contains("function srcLocaleNeutralPrefix(tail)"));
        assertTrue("注入脚本：img 分支必须使用它",
                inject.contains("var neutral = srcLocaleNeutralPrefix(tail);"));

        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);
        assertTrue("CDP 函数：必须有语言段归一化助手",
                cdp.contains("function srcLocaleNeutralPrefix(tail)"));
        assertTrue("CDP 函数：img 分支必须使用它",
                cdp.contains("var neutral = srcLocaleNeutralPrefix(tail);"));
    }

    /**
     * 后代锚点里的 {@code data-i18n} 必须能被还原成显式 NLS key。
     *
     * <p><b>为什么关键</b>：拾取归一把按钮/链接/label 包裹的控件定为拾取对象后，控件自身往往<b>没有</b>
     * {@code data-i18n}（HSBC 标在文案 {@code <span>} 上），只能按可见文案反查；而同一文案常常对应多个 key
     * （{@code reset.json} 里 8 个 key 的值都是 "Continue"），反查"文件顺序先到先得"会拿到语义不对的 key。
     * 后代锚点是唯一能取回开发者显式绑定 key 的数据源（锚点按 BFS 采集，取第一个 {@code data-i18n}）。
     */
    @Test
    public void descendantI18nKeyIsExtractedFromChildAnchors() {
        assertEquals("continue", CodegenCdpNodeExtractor.descendantI18nKey(
                java.util.List.of("#please-wait-loading", "[data-i18n=\"continue\"]", "[data-testid=\"cta\"]")));
        assertEquals("reset_password_11", CodegenCdpNodeExtractor.descendantI18nKey(
                java.util.List.of("[class*=\"spinner\"]", "[data-i18n=\"reset_password_11\"]")));
        assertNull("没有 i18n 锚点时应返回 null",
                CodegenCdpNodeExtractor.descendantI18nKey(java.util.List.of("#id", "[aria-label=\"Close\"]")));
        assertNull("空锚点列表应返回 null", CodegenCdpNodeExtractor.descendantI18nKey(java.util.List.of()));
        assertNull("null 应返回 null", CodegenCdpNodeExtractor.descendantI18nKey(null));
    }

    /**
     * 定位核心（锚点池 / 状态档 / 随机判定 / 可见性 / 名字来源）的<b>双端存在性契约</b>。
     *
     * <p>这些函数是「一类问题」的单一事实来源：{@code isStateAttr}、{@code anchorSegsOf}、
     * {@code bestAnchorSeg}、{@code isStateAnchorSeg}、{@code attrAnchorPriority}、{@code RAND_RE}、
     * {@code isZeroClip}、{@code resourceUrlTail}、{@code isRenderingHidden}、{@code labelledByText}。
     * 任一端缺失即代表两份脚本开始漂移——实际拾取走 CDP 端，只改注入脚本时<b>产物完全不变</b>
     * （2026-11-17 审计发现的 {@code roleOf} input 分支漂移即此类：注入脚本有 range/search/hidden
     * 映射，CDP 端一律兜底 textbox，导致同一元素两条路径给出不同 role）。
     */
    @Test
    public void sharedLocatorCoreIsSyncedAcrossBothCopies() throws Exception {
        String inject = LocatorCoreScript.inject();
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);

        String[] shared = {
                "function isStateAttr(",
                "function attrAnchorPriority(",
                "function segAttrName(",
                "function isStateAnchorSeg(",
                "function anchorSegsOf(",
                "function bestAnchorSeg(",
                "var RAND_RE =",
                "function isZeroClip(",
                "function isZeroClipPath(",
                "function resourceUrlTail(",
                "function isRenderingHidden(",
                "function labelledByText(",
                "function stableClassTokens(",
                "function stableAttrs(e, withState)",
                "function roleOf(",
                "function accessibleName(",
                "function nameTextOf("
        };
        for (String snippet : shared) {
            assertTrue("注入脚本缺少共享定位核心：" + snippet, inject.contains(snippet));
            assertTrue("CDP 脚本缺少共享定位核心：" + snippet, cdp.contains(snippet));
        }
    }

    /**
     * 判据数据（随机正则 / 语言表 / role 名单 / 状态属性表 / 资源属性池）必须<b>逐字一致</b>。
     *
     * <p>这些是「一类问题」的判定数据：漂移不会编译报错、也不会让既有测试红，只会让「注入侧按 A 判、
     * CDP 侧按 B 判」。而实际拾取走 CDP 端，于是「只改注入脚本」等于白改——本次审计发现的
     * {@code roleOf} input 分支漂移正是这类。上面的存在性契约守住「函数还在」，这里守住「数据没分叉」。
     */
    @Test
    public void sharedLocatorDataIsIdenticalAcrossBothCopies() throws Exception {
        String inject = LocatorCoreScript.inject();
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);

        String[] single = {
                "var RAND_RE = ",
                "var SRC_TRAILING_LOCALE = ",
                "var INTERACTIVE_ROLE = ",
                "var __containerRole = "
        };
        for (String head : single) {
            assertEquals("判据数据漂移：" + head, lineOf(inject, head), lineOf(cdp, head));
        }
        String[] blocks = {"var STATE_ATTRS = {", "var RESOURCE_URL_ATTRS = {"};
        for (String head : blocks) {
            assertEquals("判据数据漂移：" + head, blockOf(inject, head), blockOf(cdp, head));
        }
    }

    /** 取包含 {@code head} 的整行（去首尾空白）；缺失返回 {@code null}，让断言直接失败。 */
    private static String lineOf(String js, String head) {
        int i = js.indexOf(head);
        if (i < 0) return null;
        int end = js.indexOf('\n', i);
        return (end < 0 ? js.substring(i) : js.substring(i, end)).trim();
    }

    /** 取从 {@code head} 起到首个 {@code "};"} 的多行块（逐行 trim 后拼接）。 */
    private static String blockOf(String js, String head) {
        int i = js.indexOf(head);
        if (i < 0) return null;
        int end = js.indexOf("};", i);
        if (end < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (String line : js.substring(i, end + 2).split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) {
                sb.append(t).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** 右键录制链路的存在性契约：注入侧必须监听 contextmenu 并上报同名动作类型。 */
    @Test
    public void rightClickIsRecordedByInjectScript() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue("注入脚本必须监听右键", inject.contains("addEventListener('contextmenu'"));
        assertTrue("右键必须上报 contextmenu 动作类型", inject.contains("type: 'contextmenu'"));
    }

    /** 双击录制链路：必须监听 dblclick，且跳过 detail&gt;1 的第二下 click（否则双击变三个动作）。 */
    @Test
    public void doubleClickIsRecordedByInjectScript() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue("注入脚本必须监听双击", inject.contains("addEventListener('dblclick'"));
        assertTrue("双击必须上报 dblclick 动作类型", inject.contains("type: 'dblclick'"));
        assertTrue("双击的第二下 click（detail>1）必须跳过", inject.contains("if (ev.detail > 1) return;"));
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    /**
     * <b>视觉隐藏 ≠ 可排除</b>：{@code class="accessibleHidden"} / {@code .sr-only} / {@code .visually-hidden}
     * 只是看不见（clip 裁零、1px 尺寸），元素<b>仍在可访问性树里</b>——屏幕阅读器与 Playwright
     * {@code getByRole} 都能命中，而且往往是唯一的可访问名来源（图标按钮的隐藏文字标签）。
     *
     * <p>因此采集侧<b>不得</b>把它们当作「隐藏副本」回传：一旦回传，生成侧就会产出
     * {@code :not(.accessibleHidden)}，等于把无障碍内容判成垃圾、并让 {@code @RoleElement} 无从生成。
     * 只有「渲染树剔除 ⇒ 同时 AX 树剔除」的形态（{@code display:none} / {@code hidden} 属性 /
     * {@code aria-hidden="true"}）才可以作为排除依据，而这三者已由 Java 侧固定条件覆盖，
     * 不需要页面侧采集。
     *
     * <p>本用例是<b>防回退护栏</b>：两端只要再出现 {@code hiddenPeerMarks} 采集就红。
     */
    @Test
    public void visualOnlyHiddenClassesAreNotCollectedAsExclusions() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertFalse("注入脚本不得采集 class 型视觉隐藏标记", inject.contains("hiddenPeerMarks"));
        assertTrue("可见性判定必须写明 AX 树语义边界", inject.contains("仍在可访问性树里"));

        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);
        assertFalse("CDP 函数不得采集 class 型视觉隐藏标记", cdp.contains("hiddenPeerMarks"));
    }

    /**
     * 深度：两端都必须支持「无锚点层用 {@code :nth-of-type} 补位」，且补位有上限。
     *
     * <p>历史上任一层无锚点即整条链作废，复杂页面（中间是纯布局 div）因此一条祖先候选都产不出，
     * 只能退到绝对 XPath。
     */
    @Test
    public void bothSidesSupportBoundedFillerSegments() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue(inject.contains("function fallbackSeg("));
        assertTrue(inject.contains("MAX_FILLER_LAYERS"));
        assertTrue("可见性必须判祖先 display:none", inject.contains("pcs.display === 'none'"));

        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);
        assertTrue(cdp.contains("function fallbackSeg("));
        assertTrue(cdp.contains("MAX_FILLER_LAYERS"));
        assertTrue("CDP 可见性必须判祖先 display:none", cdp.contains("pcs.display === 'none'"));
    }

    /** R7-02/T02：两处 JS 深度 + Java Scorer 深度 + 补位上限必须同源。 */
    @Test
    public void ancestorBudgetConstantsAreInSync() throws Exception {
        String inject = LocatorCoreScript.inject();
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String cdp = (String) f.get(null);

        assertTrue("inject 深度 12", inject.contains("ancestorChain(target, 12)"));
        assertTrue("CDP 深度 12", cdp.contains("ancestorChain(target, 12)"));
        assertTrue(inject.contains("var MAX_FILLER_LAYERS = 4;"));
        assertTrue(cdp.contains("var MAX_FILLER_LAYERS = 4;"));
        assertEquals(12, com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.CodegenScorer.MAX_NEST_DEPTH);
    }

    /**
     * 悬浮即显示 locator（对标 {@code page.pause()}）的<b>页面侧契约</b>。
     *
     * <p>① mouseover 必须上报轻量元素标识（不传重量级 factsOf，否则高频重入卡死主线程）；
     * ② Java 回显 API 必须存在且写到高亮框；③ 换元素时先清旧回显，避免显示错位代码。
     */
    @Test
    public void hoverPreviewReportsLightweightSelectorAndAcceptsLocatorHint() throws Exception {
        String inject = LocatorCoreScript.inject();
        assertTrue("必须有轻量 hover 元素标识函数", inject.contains("function hoverSelectorOf("));
        assertTrue("mouseover 必须上报 hover 事件", inject.contains("type: 'hover'"));
        assertTrue("hover 上报不得携带重量级 factsOf", !inject.contains("factsOf(el), framePath: framePathOf()"));
        assertTrue("必须有 locator 回显 API", inject.contains("__CODEGEN_SET_LOCATOR__"));
        assertTrue("换元素时必须清理旧回显", inject.contains("hint.style.display = 'none'; hint.textContent = ''"));
        // 悬浮裁决 → 点击消费同一条结论：hover 与 click 必须用同一身份函数算出 hoverKey。
        // 兼容两种实现：直接内联，或独立 try/catch 兜底后赋给局部变量（避免单个 facts 异常吞掉整次上报）。
        assertTrue("click 事件必须携带 hoverKey（同一身份函数）",
                inject.contains("hoverKey: hoverSelectorOf(target)")
                        || (inject.contains("hk = hoverSelectorOf(target)") && inject.contains("hoverKey: hk")));
        assertTrue("悬浮上报的 selector 必须来自同一身份函数",
                inject.contains("var identity = stableIdentitySelOf(el);")
                        && inject.contains("var sel = identity || hoverSelectorPathOf(el);"));
        assertTrue("hover 必须标明是否为真·属性身份（决定能否直接当定位器展示）",
                inject.contains("identity: !!identity"));
        // R5-01：hover 预览与 hover 录制拆通道——预览随 mouseover/scroll 刷新，
        // 动作只在元素上停留超过 dwell 后发一次，鼠标扫过页面不再产出一串 hover()。
        assertTrue("hoverAction 必须由停留计时器发出", inject.contains("var HL_HOVER_DWELL_MS = 600;"));
        assertTrue("换元素时才重新计时", inject.contains("hlArmHoverAction(el, ev)"));
        assertTrue("鼠标移出/移动必须取消 hoverAction",
                inject.contains("document.addEventListener('mouseout', hlOnOut, true)"));
        assertTrue("同一元素只上报一次 hoverAction", inject.contains("hlHoverSeen.add(el)"));
        assertTrue("N-04：只有菜单/下拉触发器才录 hoverAction",
                inject.contains("function isMenuHoverTarget(") && inject.contains("!isMenuHoverTarget(el)"));
        assertTrue("N-09：隐藏排除符合并为一次查询",
                inject.contains("var HIDDEN_EXCLUDES_ALL = HIDDEN_EXCLUDES.join('');"));
        assertTrue("R7-07：新会话清空 hover 去重表", inject.contains("hlHoverSeen = (typeof WeakSet"));
        assertTrue("R7-08/O-01：候选分批且加固层预留位",
                inject.contains("c.plain.slice(0, 4)") && inject.contains("c.hard.slice(0, 2)")
                        && inject.contains("c.hard.slice(2, 6)"));
        assertTrue("hlFlush 不得发 hoverAction",
                inject.contains("hlFlush 绝不发动作事件"));
        // 导航型元素（Back/Cancel）点击后立即跳页：必须用捕获阶段的 location.href 归属 Page，
        // 否则异步落库时 page.url() 已是新页面，代码生成到错误的 Page 里（用户看到"没产生代码"）。
        assertTrue("click 事件必须携带点击那一刻的 url（顶层文档，iframe 内也按主页面归属）",
                inject.contains("url: eventUrlOf()"));
        assertTrue("eventUrlOf 必须优先取顶层文档 href", inject.contains("window.top.location.href"));
        long eventUrlCount = inject.lines().filter(l -> l.contains("url: eventUrlOf()")).count();
        assertTrue("所有交互事件（click/contextmenu/dblclick/fill/change/press）都必须带 url，实际=" + eventUrlCount,
                eventUrlCount >= 6);
    }

    /** N-16：面板代码区走 Monaco 差量编辑，列表只保留最近 500 行并显示总数。 */
    @Test
    public void panelUsesDiffEditsAndCapsLists() throws Exception {
        String panel;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("codegen/panel.js")) {
            assertNotNull("panel.js 必须在 classpath 上", in);
            panel = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue("不得无条件全量替换代码区", !panel.contains("editors[tab].setValue(code)"));
        assertTrue("Monaco 必须走 executeEdits 差量更新", panel.contains("editor.executeEdits('codegen-regen'"));
        assertTrue("只读编辑器差量失败必须回落 setValue",
                panel.contains("model.getValue() !== code") && panel.contains("editor.setValue(code)"));
        assertTrue("R7-01：getPositionAt offset 不再 +1", !panel.contains("getPositionAt(prefix + 1)"));
        assertTrue("R7-01：差量前后有 undo stop", panel.contains("editor.pushUndoStop()"));
        assertTrue("R7-04：DOM 裁剪同步回收 entries",
                panel.contains("delete entries[removed.dataset.pickId]"));
        assertTrue("R7-04：新会话 elements 序号归零", panel.contains("window.__codegenElementsSeq = 0"));
        assertTrue("Elements 上限 500", panel.contains("tbody.children.length > 500"));
        assertTrue("Steps 上限 500", panel.contains("list.children.length > 500"));
        assertTrue("超限显示最近 500", panel.contains("显示最近 500"));
    }

    /**
     * URL 类属性锚点必须<b>语言中性</b>：{@code href='/x?lang=en_US'} 不得把 en_US 硬编码进定位器，
     * 否则切到 zh-HK 后定位器失效（与图片 src 的语言尾标归一化同类问题）。
     */
    @Test
    public void urlAttributeAnchorsStripLanguageQuery() throws Exception {
        String locator = LocatorCoreScript.inject();
        assertTrue("必须识别 URL 类属性", locator.contains("function isUrlAttr("));
        assertTrue("必须有 URL 稳定前缀函数", locator.contains("function urlStablePrefix("));
        assertTrue("URL 锚点必须走前缀剥离", locator.contains("isUrlAttr(n) ? urlStablePrefix(n, v)"));
        assertTrue("剥离后必须生成 ^= 前缀匹配（而非精确匹配整值）",
                locator.contains("attrs[i].prefix ? '^=' : '='"));
        assertTrue("属性名识别必须兼容 ^=/$/ *=", locator.contains("(?:\\^|\\$|\\*)?="));
    }

    /** 导航补注要能修复半损坏的命名空间，并保留完整的 UI 恢复 API。 */
    @Test
    public void injectScriptSelfHealsPartialNamespaceAndKeepsUiApi() throws Exception {
        String inject = LocatorCoreScript.inject();

        assertTrue("不得再仅凭对象存在就跳过注入",
                !inject.contains("if (window.__CODEGEN__) return;"));
        assertTrue("幂等保护必须校验 getInfo", inject.contains("typeof window.__CODEGEN__.getInfo === 'function'"));
        assertTrue("幂等保护必须校验 recorder.start",
                inject.contains("typeof window.__CODEGEN__.recorder.start === 'function'"));
        assertTrue("幂等保护必须校验高亮 API",
                inject.contains("typeof window.__CODEGEN_SET_HIGHLIGHT__ === 'function'"));
        assertTrue("幂等保护必须校验状态条 API",
                inject.contains("typeof window.__CODEGEN_SET_STATUS__ === 'function'"));
        assertTrue("导航恢复必须依赖 locator 回显 API",
                inject.contains("typeof window.__CODEGEN_SET_LOCATOR__ === 'function'"));
    }

    /** CSS Modules 短 hash 必须双端同口径剥离，否则 Java 仍会写出带 hash 的死定位器。 */
    @Test
    public void cssModulesHashTailIsStrippedOnInjectedSide() throws Exception {
        String inject = LocatorCoreScript.inject();

        assertTrue("注入侧必须有 CSS Modules hash 剥离函数",
                inject.contains("function cssModuleStableToken("));
        assertTrue("stableClassTokens 必须用剥离后的 token",
                inject.contains("var t = cssModuleStableToken(raw[i]);"));
        assertTrue("混合大小写+数字短 hash 必须识别",
                inject.contains("[A-Z]/.test(h) && /[a-z]/.test(h) && /[0-9]/.test(h)"));
    }

    /**
     * {@code IFRAME_OWNER_FN} 是随机串判据的第 3 份副本：注入侧、CDP 侧、父 frame 侧必须逐字同源，
     * 否则同一 id 在一侧判「稳定」、另一侧判「随机」，同一元素得到两条不同定位器。
     *
     * <p>取值必须走反射：该常量是编译期常量，直接引用会被 javac 内联进测试 class 的常量池，
     * 于是同一份 5.5KB 脚本在产物里出现三份（SpotBugs {@code HSC_HUGE_SHARED_STRING_CONSTANT}），
     * 也让「只保留一份实现」的意图在字节码层面失真。
     */
    @Test
    public void iframeOwnerFnStaysAlignedWithCore() throws Exception {
        String core = LocatorCoreScript.cdp();
        Field field = CodegenCdpNodeExtractor.class.getDeclaredField("IFRAME_OWNER_FN");
        field.setAccessible(true);
        String fn = (String) field.get(null);

        // 高熵：≥12 位、≥3 数字、≥5 字母（旧副本是「≥8 位 + 大小写」）
        assertTrue("高熵阈值必须与核心同口径", fn.contains("[A-Za-z0-9]{12,}"));
        assertFalse("不得保留 8 位高熵阈值", fn.contains("[A-Za-z0-9]{8,}"));
        assertTrue(core.contains("[A-Za-z0-9]{12,}"));

        // Radix 夹心：尾随下划线可有可无
        assertTrue("_R_ 不得强制尾随下划线", fn.contains("_R_[A-Za-z0-9]{4,}_?"));
        assertTrue(core.contains("_R_[A-Za-z0-9]{4,}"));

        // 稳定前缀/后缀：同一套正则（1~3 位框架序号 + UUID 无后缀 + 去前导分隔符）
        String prefixRegex =
                "var m = id.match(/^(.*?)(?:_R_[A-Za-z0-9]{4,}_|:r\\d+:|\\d{4,}-|-\\d{4,}|\\d{4,}$|[0-9a-f]{8,})/i);";
        String suffixRegex =
                "var m = id.match(/^(?:_R_[A-Za-z0-9]{4,}_?|:r\\d+:|\\d{4,}-?|-\\d{4,}-?|[0-9a-f]{8,}-?)(.*)$/i);";
        String uuidGuard =
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return '';";
        for (String snippet : new String[]{prefixRegex, suffixRegex, uuidGuard, "replace(/^[-_]+/, '')"}) {
            assertTrue("副本缺少与核心同源的片段: " + snippet, fn.contains(snippet));
        }
        for (String snippet : new String[]{prefixRegex, suffixRegex, uuidGuard,
                "(?:el|ant|mat|mui|rc|downshift|ng-tns|react-select|headlessui)[-_][a-z0-9_-]*-",
                "replace(/^[-_]+/, '')"}) {
            assertTrue("核心缺少契约片段: " + snippet, core.contains(snippet));
        }
    }

}
