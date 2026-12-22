package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenFacts;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.nls.NlsReverseLookup;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.LocatorCounter;
import com.hsbc.cmb.hk.dbb.automation.framework.web.utils.NLSUtils;
import org.junit.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link CodegenCdpNodeExtractor} 的 AX（Accessibility 域）语义集成契约。
 *
 * <p>这是"为什么很多元素没走 {@code @RoleElement}"的修复核心：页面侧 {@code roleOf} 只是标签推断，
 * {@code <label>}/{@code <div>}/{@code <span>} 全落成 {@code label}/{@code generic} —— 前者在
 * {@code AriaRole} 里没有常量、后者无语义，都只能退化成又长又脆的结构 CSS。而浏览器 AX 树里的 role
 * （radio/checkbox/textbox/link…）才是 Playwright {@code getByRole} 真正匹配的东西。
 */
public class CodegenCdpNodeExtractorAxTest {

    /** 页面侧事实：点的是 label，推断出的 role 不可定位。 */
    private static final String JS_LABEL_FACTS = "{\"self\":{\"role\":\"label\",\"name\":\"Physical Security Device\","
            + "\"tag\":\"label\",\"cssSelector\":\"label:nth-of-type(2)\",\"nth\":1},\"ancestors\":[]}";

    @Test
    public void axRoleAndNameOverrideTagInference() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("radio", "Physical Security Device", false);

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull(entry);
        assertEquals("AX 给出的才是 getByRole 能命中的角色", "radio", entry.role);
        assertEquals("Physical Security Device", entry.name);
        assertEquals(LocatorStrategy.ROLE, entry.strategy);
        assertEquals("role=radio[name=\"Physical Security Device\"]", entry.selector);
    }

    @Test
    public void ignoredAxNodeFallsBackToPageSideFacts() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("LabelText", "Physical Security Device", true);

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull(entry);
        assertEquals("ignored 节点的 AX 语义不可信，必须回退页面侧推断", "label", entry.role);
        assertEquals("role 不可定位 ⇒ 回退 CSS，绝不降级成 AriaRole.GENERIC",
                LocatorStrategy.CSS, entry.strategy);
        assertEquals("label:nth-of-type(2)", entry.cssSelector);
    }

    @Test
    public void unavailableAxKeepsPageSideFacts() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = null;   // Accessibility 域不可用 / 命令失败

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull("AX 不可用不能导致拾取失败", entry);
        assertEquals("label", entry.role);
        assertEquals(LocatorStrategy.CSS, entry.strategy);
    }

    /**
     * 勾选态从注入脚本事实透传到条目：录制「取消勾选」时 {@code checked=false} 必须保住，
     * 否则生成侧只能退回恒 {@code check()}，产物终态与录制相反。
     */
    @Test
    public void checkedStatePropagatesFromFactsToEntry() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json("{\"self\":{\"role\":\"checkbox\",\"name\":\"Remember me\",\"tag\":\"input\","
                + "\"cssSelector\":\"#rm\",\"nth\":0,\"checked\":false},\"ancestors\":[]}");
        cdp.axNode = axNode("checkbox", "Remember me", false);

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull(entry);
        assertFalse("取消勾选必须透传 checked=false", entry.checked);
        assertEquals("input", entry.tag);
    }

    @Test
    public void axFailureDoesNotAbortExtraction() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.throwOnAx = true;

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull(entry);
        assertEquals("label", entry.role);
    }

    @Test
    public void nonLocatableAxRoleDoesNotDiscardLocatableInference() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json("{\"self\":{\"role\":\"button\",\"name\":\"Next\",\"tag\":\"button\","
                + "\"cssSelector\":\"button:nth-of-type(1)\"},\"ancestors\":[]}");
        // AX 报 generic（容器语义）但名字为空：不能据此把可定位的 button 推断丢掉
        cdp.axNode = axNode("generic", "", false);

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNotNull(entry);
        assertEquals("button", entry.role);
        assertEquals("Next", entry.name);
        assertEquals(LocatorStrategy.ROLE, entry.strategy);
    }

    /**
     * 0 命中：拾取阶段只给 role 候选（并标记欠账），复核结果由调用方在生成前取，
     * 非唯一时必须回退 CSS —— 否则产物能编译但跑不通。
     */
    @Test
    public void zeroHitRoleCandidateIsFlaggedForCssFallback() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("radio", "Physical Security Device", false);

        CodegenCdpNodeExtractor extractor = extractor(cdp, 0);
        CodegenEntry entry = extractor.extract(300L);

        assertNotNull(entry);
        assertEquals("role 事实保留（动作派生需要它）", "radio", entry.role);
        assertEquals("拾取阶段只给候选，不做同步复核", LocatorStrategy.ROLE, entry.strategy);
        assertTrue("必须标记为待生成前复核", extractor.requiresDeferredRoleVerification(entry));
        assertEquals("引擎 0 命中 ⇒ 调用方据此回退 CSS", 0, extractor.countRoleMatches(entry));
    }

    /** 多命中：运行期会 strict violation，复核结果为 >1 ⇒ 调用方回退 CSS。 */
    @Test
    public void ambiguousRoleCandidateIsFlaggedForCssFallback() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("radio", "Physical Security Device", false);

        CodegenCdpNodeExtractor extractor = extractor(cdp, 2);
        CodegenEntry entry = extractor.extract(300L);

        assertNotNull(entry);
        assertEquals(LocatorStrategy.ROLE, entry.strategy);
        assertEquals("角色定位命中多个 ⇒ 调用方回退 CSS", 2, extractor.countRoleMatches(entry));
    }

    @Test
    public void uniqueRoleCandidateKeepsRoleStrategy() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("radio", "Physical Security Device", false);

        CodegenCdpNodeExtractor extractor = extractor(cdp, 1);
        CodegenEntry entry = extractor.extract(300L);

        assertNotNull(entry);
        assertEquals(LocatorStrategy.ROLE, entry.strategy);
        assertEquals("唯一命中 ⇒ 保留 role 策略", 1, extractor.countRoleMatches(entry));
    }

    /** 文本语义同一性必须有两边证据：role 命中数唯一，元素身份也必须能解析成唯一集合。 */
    @Test
    public void roleNameCountAndIdentityAreBothChecked() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json(JS_LABEL_FACTS);
        cdp.axNode = axNode("radio", "Physical Security Device", false);
        cdp.semanticIdentities.add("element-1");

        CodegenEntry entry = extractor(cdp, 1).extract(300L);
        assertNotNull(entry);

        CodegenCdpNodeExtractor unique = extractor(cdp, 1);
        assertTrue("role 命中数与元素身份都唯一时才放行",
                unique.isRoleNameCountAndIdentityUnique(entry));

        CodegenCdpNodeExtractor ambiguous = extractor(cdp, 2);
        assertFalse("role 命中多个时，即使元素身份唯一也必须拒绝",
                ambiguous.isRoleNameCountAndIdentityUnique(entry));

        cdp.semanticIdentities = new JsonArray();
        assertFalse("元素身份不可解析时不得放行",
                unique.isRoleNameCountAndIdentityUnique(entry));
    }

    /**
     * 容器根（document / RootWebArea / &lt;html&gt; / &lt;body&gt;）不是真实交互目标：命中它们
     * 实为点了页面背景或弹窗遮罩，必须判为无效拾取（不生成条目，动作一并忽略）。
     */
    @Test
    public void containerRootDocumentIsRejected() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json("{\"self\":{\"role\":\"document\",\"name\":\"whole page text...\","
                + "\"tag\":\"html\"},\"ancestors\":[]}");
        cdp.axNode = null;   // AX 不可用 ⇒ 保留页面侧推断的 document 角色

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNull("背景/遮罩点击不应生成条目", entry);
    }

    @Test
    public void containerRootBodyTagIsRejected() {
        FakeAx cdp = new FakeAx();
        cdp.facts = json("{\"self\":{\"role\":\"generic\",\"name\":\"\",\"tag\":\"body\"},\"ancestors\":[]}");
        cdp.axNode = null;

        CodegenEntry entry = extractor(cdp).extract(300L);

        assertNull("点击 <body> 背景不应生成条目", entry);
    }

    // ------------------------------------------------------------------

    private static CodegenCdpNodeExtractor extractor(FakeAx cdp) {
        return extractor(cdp, 1);
    }

    /** @param roleHits 真实引擎（{@code getByRole(role, {name, exact:true}).count()}）的命中数 */
    private static CodegenCdpNodeExtractor extractor(FakeAx cdp, int roleHits) {
        return new CodegenCdpNodeExtractor(cdp, new NlsReverseLookup(new String[0]), new LocatorCounter() {
            @Override
            public int count(String cssSelector) {
                return 1;
            }

            @Override
            public int countByRole(String role, String name) {
                return roleHits;
            }
        });
    }

    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    private static JsonObject axNode(String role, String name, boolean ignored) {
        JsonObject node = new JsonObject();
        node.addProperty("ignored", ignored);
        if (role != null) {
            JsonObject r = new JsonObject();
            r.addProperty("type", "role");
            r.addProperty("value", role);
            node.add("role", r);
        }
        if (name != null) {
            JsonObject n = new JsonObject();
            n.addProperty("type", "computedString");
            n.addProperty("value", name);
            node.add("name", n);
        }
        return node;
    }

    /** 最小 CDP 假会话：只应答抽取链路用到的命令。 */
    private static final class FakeAx implements CdpTransport {

        JsonObject facts = json("{\"self\":{\"role\":\"generic\",\"name\":\"\",\"tag\":\"div\"},\"ancestors\":[]}");
        JsonObject axNode;
        boolean throwOnAx;
        JsonArray semanticIdentities = new JsonArray();

        @Override
        public JsonObject send(String method, Map<String, Object> params) {
            switch (method) {
                case "DOM.resolveNode": {
                    JsonObject object = new JsonObject();
                    object.addProperty("objectId", "obj-1");
                    JsonObject payload = new JsonObject();
                    payload.add("object", object);
                    return payload;
                }
                case "Runtime.callFunctionOn": {
                    JsonObject remote = new JsonObject();
                    remote.addProperty("type", "object");
                    remote.add("value", facts);
                    JsonObject payload = new JsonObject();
                    payload.add("result", remote);
                    return payload;
                }
                case "Runtime.evaluate": {
                    JsonObject remote = new JsonObject();
                    remote.addProperty("type", "object");
                    remote.add("value", semanticIdentities);
                    JsonObject payload = new JsonObject();
                    payload.add("result", remote);
                    return payload;
                }
                case "Accessibility.getPartialAXTree": {
                    if (throwOnAx) throw new IllegalStateException("AX unavailable");
                    if (axNode == null) return null;
                    JsonArray nodes = new JsonArray();
                    nodes.add(axNode);
                    JsonObject payload = new JsonObject();
                    payload.add("nodes", nodes);
                    return payload;
                }
                case "Page.getFrameTree": {
                    JsonObject frame = new JsonObject();
                    frame.addProperty("id", "MAIN");
                    JsonObject tree = new JsonObject();
                    tree.add("frame", frame);
                    JsonObject payload = new JsonObject();
                    payload.add("frameTree", tree);
                    return payload;
                }
                case "DOM.describeNode": {
                    JsonObject node = new JsonObject();
                    JsonObject payload = new JsonObject();
                    payload.add("node", node);
                    return payload;
                }
                default:
                    return null;
            }
        }
    }

    /** 字段命名短提示：去掉序号、截断长句，生成稳定可读的英文语义线索。 */
    @Test
    public void shortSemanticHintProducesReadableNameBasis() {
        assertEquals("Start your registration",
                CodegenCdpNodeExtractor.shortSemanticHint("1. Start your registration"));
        assertEquals("The username and password created below",
                CodegenCdpNodeExtractor.shortSemanticHint(
                        "The username and password created below are for your future logon to Business Internet Banking."));
    }

    /** 上下文提示必须从最近祖先开始：页面 brand header 不能压过紧邻的字段容器。 */
    @Test
    public void contextHintUsesNearestAncestorFirst() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"generic","name":"","tag":"span",
                         "className":"new-password-hint-text","cssSelector":"span.new-password-hint-text"},
                 "ancestors":[
                   {"id":"newPasswordHint","className":"new-password-hint","cssSelector":"div#newPasswordHint"},
                   {"label":"HSBC HK Business Express","className":"header","cssSelector":"header"}
                 ]}
                """));

        assertEquals("newPasswordHint", contextHint(facts));
    }

    /** 字段上下文已含 hint 时不再叠加 "hint text"，避免 newPasswordHintHintText。 */
    @Test
    public void fieldHelpHintDoesNotDuplicateHintSuffix() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"generic","name":"Do not enter your 6-digit Mobile Security Key PIN",
                         "tag":"span","className":"new-password-hint-text",
                         "cssSelector":"span.new-password-hint-text"},
                 "ancestors":[
                   {"id":"newPasswordHint","className":"form-group","cssSelector":"div#newPasswordHint"},
                   {"label":"HSBC HK Business Express","className":"header","cssSelector":"header"}
                 ]}
                """));

        assertEquals("newPasswordHint", deriveHint(facts));
    }

    /** TOOLTIP 没有所属字段时，不能用提示气泡自身文案命名。 */
    @Test
    public void tooltipWithoutOwnerDoesNotUseItsOwnText() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"StaticText","name":"Password rules","tag":"span",
                "className":"tooltip","cssSelector":"span.tooltip","label":"Password rules"},
                "ancestors":[]}
                """));

        assertNull(deriveHint(facts));
    }

    /** tooltip 触发图标必须取同一字段容器里的 input id，不能退到远处 header 的 Business。 */
    @Test
    public void tooltipTriggerUsesInputAnchorAsOwner() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Tooltip","tag":"a","className":"popover-tooltip",
                         "cssSelector":"a.popover-tooltip","attrs":{"aria-label":"Tooltip"}},
                 "ancestors":[
                   {"className":"form-group","cssSelector":"div.form-group","childAnchors":["#authenticationCode"]},
                   {"label":"Business","className":"header","cssSelector":"header","childAnchors":[]}
                 ]}
                """));

        assertEquals("authenticationCode", deriveHint(facts));
    }

    /** tooltip 关闭按钮同样属于所属字段，而不是页面级区块标题。 */
    @Test
    public void tooltipCloseUsesInputAnchorAsOwner() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Close tooltip","tag":"a","className":"tooltip-close",
                         "cssSelector":"a.tooltip-close","attrs":{"aria-label":"Close tooltip"}},
                 "ancestors":[
                   {"className":"form-group","cssSelector":"div.form-group","childAnchors":["#authenticationCode"]},
                   {"label":"Business","className":"header","cssSelector":"header","childAnchors":[]}
                 ]}
                """));

        assertEquals("authenticationCode", deriveHint(facts));
    }

    /** close/dismiss 同义 token 同样按 tooltip 所属字段命名，不绑定 tooltip-close 字面类名。 */
    @Test
    public void tooltipDismissVariantUsesInputAnchorAsOwner() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Dismiss tooltip","tag":"a","className":"popover-dismiss",
                         "cssSelector":"a.popover-dismiss","attrs":{"aria-label":"Dismiss tooltip"}},
                 "ancestors":[
                   {"className":"form-group","cssSelector":"div.form-group","childAnchors":["#authenticationCode"]},
                   {"label":"Business","className":"header","cssSelector":"header","childAnchors":[]}
                 ]}
                """));

        assertEquals("authenticationCode", deriveHint(facts));
    }

    /** form-input / el0 这类泛化控件 id 不是字段语义，不能冒充所属字段。 */
    @Test
    public void tooltipOwnerIgnoresGenericControlAnchors() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Tooltip","tag":"a","className":"popover-tooltip",
                         "cssSelector":"a.popover-tooltip","attrs":{"aria-label":"Tooltip"}},
                 "ancestors":[
                   {"className":"form-group","cssSelector":"div.form-group",
                    "childAnchors":["#form-input","#el0","[aria-label='Tooltip']"]},
                   {"label":"Business","className":"header","cssSelector":"header","childAnchors":[]}
                 ]}
                """));

        assertNull("泛化锚点和区块标题都不能冒充所属字段", deriveHint(facts));
    }

    /** 没有字段锚点、只有页面区块标题时不能借标题命名，否则就是 businessTooltipText 的根因。 */
    @Test
    public void tooltipDoesNotBorrowUnrelatedSectionTitle() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"generic","name":"Password rules","tag":"span","className":"tooltip",
                         "cssSelector":"span.tooltip","label":"Password rules"},
                 "ancestors":[{"label":"Business","className":"header","cssSelector":"header"}]}
                """));

        assertNull(deriveHint(facts));
    }

    private static String contextHint(CodegenFacts facts) throws Exception {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor(
                new FakeAx(), new NlsReverseLookup(new String[0]), sel -> 1);
        Method method = CodegenCdpNodeExtractor.class.getDeclaredMethod("findContextHint", CodegenFacts.class);
        method.setAccessible(true);
        return (String) method.invoke(extractor, facts);
    }

    /**
     * 弹窗里的词典文案控件：容器标题必须补足「区域」语义。
     *
     * <p>只取控件文案会得到 {@code continueBtn}（多个弹窗分不清属于哪个流程），只取容器标题会得到
     * {@code forgotUsernameBtn}（同弹窗的 Continue / Cancel 又会撞名），故合成为
     * {@code Forgot username Continue}。
     */
    @Test
    public void nlsControlInsideDialogMergesContainerTitle() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Continue","tag":"button",
                         "cssSelector":"div[role='dialog'] button:nth-of-type(1)",
                         "attrs":{"data-i18n":"continue_button"}},
                 "ancestors":[
                   {"role":"dialog","className":"dialog","cssSelector":"div[role='dialog']",
                    "childAnchors":["[data-i18n='forgot_username']"]}
                 ]}
                """));

        assertEquals("Forgot username Continue", deriveHint(facts,
                "{\"en\":{\"forgot_username\":\"Forgot username\","
                        + "\"continue_button\":\"Continue\"}}"));
    }

    /**
     * 通用控件词（Close）本身不承载业务语义：提示只取容器标题，
     * 动作词由规划阶段的 {@code withAffordanceAction} 从 AX 名并入（见 CodegenFieldNamingTest）。
     */
    @Test
    public void genericNlsControlInsideDialogKeepsOnlyContainerTitle() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Close","tag":"button",
                         "cssSelector":"div[role='dialog'] button:nth-of-type(2)",
                         "attrs":{"data-i18n":"forgot_username_button"}},
                 "ancestors":[
                   {"role":"dialog","className":"dialog","cssSelector":"div[role='dialog']",
                    "childAnchors":["[data-i18n='forgot_username']"]}
                 ]}
                """));

        assertEquals("Forgot username", deriveHint(facts,
                "{\"en\":{\"forgot_username\":\"Forgot username\","
                        + "\"forgot_username_button\":\"Close\"}}"));
    }

    /** 没有边界容器时不得借页面 header 标题命名：仍用控件自身文案。 */
    @Test
    public void nlsControlOutsideContainerKeepsOwnText() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"button","name":"Continue","tag":"button","cssSelector":"button.continue",
                         "attrs":{"data-i18n":"continue_button"}},
                 "ancestors":[{"label":"Business","className":"header","cssSelector":"header"}]}
                """));

        assertEquals("Continue", deriveHint(facts, "{\"en\":{\"continue_button\":\"Continue\"}}"));
    }

    /**
     * 词条 key 尾部的部件词只存在于 key 里：{@code forgot_username_title} 的文案只有
     * "Forgot username"，不补 title 就会与弹窗本体、与触发按钮共用 {@code forgotUsername} 基名。
     */
    @Test
    public void nlsTitleKeyAddsPartWordToHint() throws Exception {
        CodegenFacts facts = CodegenFacts.fromJson(json("""
                {"self":{"role":"generic","name":"Forgot username","tag":"div",
                         "cssSelector":"div.dialog__title",
                         "attrs":{"data-i18n":"forgot_username_title"}},
                 "ancestors":[]}
                """));

        assertEquals("Forgot username title", deriveHint(facts,
                "{\"en\":{\"forgot_username_title\":\"Forgot username\"}}"));
    }

    /** key 尾部不是部件词（page / button）时不得凭空加 title：页标题、按钮保持原标题。 */
    @Test
    public void keyWithoutPartWordKeepsPlainHint() throws Exception {
        CodegenFacts heading = CodegenFacts.fromJson(json("""
                {"self":{"role":"heading","name":"Log on to Business Internet Banking","tag":"h1",
                         "cssSelector":"h1.page-title","attrs":{"data-i18n":"title_username_page"}},
                 "ancestors":[]}
                """));

        assertEquals("Log on to Business Internet Banking", deriveHint(heading,
                "{\"en\":{\"title_username_page\":\"Log on to Business Internet Banking\"}}"));
    }

    private static String deriveHint(CodegenFacts facts) throws Exception {
        return deriveHint(facts, null);
    }

    /** 带 NLS 词条的提示推导：词典文案需要真实 bundle 才能解析 data-i18n。 */
    private static String deriveHint(CodegenFacts facts, String nlsJson) throws Exception {
        Path bundle = nlsJson == null ? null : Files.createTempFile("codegen-hint-", ".json");
        try {
            NlsReverseLookup lookup;
            if (bundle == null) {
                lookup = new NlsReverseLookup(new String[0]);
            } else {
                Files.writeString(bundle, nlsJson, StandardCharsets.UTF_8);
                NLSUtils.setLanguage("en");
                lookup = new NlsReverseLookup(new String[]{bundle.toString()});
            }
            CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor(new FakeAx(), lookup, sel -> 1);
            Method method = CodegenCdpNodeExtractor.class.getDeclaredMethod("deriveNameHint", CodegenFacts.class);
            method.setAccessible(true);
            Object hint = method.invoke(extractor, facts);
            if (hint == null) return null;
            Method text = hint.getClass().getDeclaredMethod("text");
            text.setAccessible(true);
            return (String) text.invoke(hint);
        } finally {
            NLSUtils.reset();
            if (bundle != null) Files.deleteIfExists(bundle);
        }
    }
}
