package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 动态显示态元素合并与基于邻近表单语义的字段命名。 */
public class CodegenFieldPlannerTooltipStateTest {

    private static final String[] NLS = {"nls/login.nls.json"};

    /** 三个不同 tooltip 的 Close 按钮共享 button_close ⇒ 合并为一个状态类定位器字段。 */
    @Test
    public void tooltipCloseButtonsMergeIntoOneStateScopedField() {
        CodegenEntry a = close("button|close#5", ".tooltip:has(> [data-i18n='NLS_item_5']) a.tooltip-close");
        CodegenEntry b = close("button|close#38", ".tooltip:has(> [data-i18n='NLS_item_38']) a.tooltip-close");
        CodegenEntry c = close("button|close#14", ".tooltip:has(> [data-i18n='NLS_item_14']) a.tooltip-close");
        c.withDynamicScopeCss("div[class*=\"show-tooltip\"] > a[class*=\"tooltip-close\"]");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(a, b, c), NLS, Map.of(), Set.of());

        Assert.assertEquals("三个 tooltip 关闭按钮只应声明一个字段", 1, plan.fields.size());
        Assert.assertEquals("tooltipCloseBtn", plan.fields.get(0).fieldName);
        Assert.assertTrue("必须使用当前显示态作用域，而不是文案锚点",
                plan.fields.get(0).annotation.contains("show-tooltip"));
        Assert.assertTrue(plan.fields.get(0).annotation.contains("tooltip-close"));
        Assert.assertEquals("动作仍逐条保留，回放时三次点击都引用同一字段",
                3, plan.actionFields.size());
        for (CodegenFieldSpec spec : plan.actionFields) {
            Assert.assertEquals("tooltipCloseBtn", spec.fieldName);
        }
    }

    /**
     * 导航恢复路径产出的动态作用域 CSS 从未计数（旧 DOM 已销毁，matchCount = 不可判定）：
     * 产物必须显式 REVIEW。此前 {@code !dynamicState} 把这个提示排除在外，一条从未校验过的
     * 作用域选择器就这么静默进了页面对象。
     */
    @Test
    public void unverifiedDynamicScopeCount_isFlaggedInComment() {
        CodegenEntry a = close("button|close#5", ".tooltip:has(> [data-i18n='NLS_item_5']) a.tooltip-close")
                .withMatchCount(CodegenEntry.ROLE_HITS_UNDETERMINABLE);
        CodegenEntry b = close("button|close#38", ".tooltip:has(> [data-i18n='NLS_item_38']) a.tooltip-close")
                .withMatchCount(CodegenEntry.ROLE_HITS_UNDETERMINABLE);
        b.withDynamicScopeCss("div[class*=\"show-tooltip\"] > a[class*=\"tooltip-close\"]");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(a, b), NLS, Map.of(), Set.of());

        String comment = plan.fields.get(0).comment;
        Assert.assertTrue("必须标注作用域选择器未计数: " + comment,
                comment != null && comment.contains("[REVIEW]: dynamic scope selector was NOT counted"));
        Assert.assertTrue("原有的动态作用域说明不得丢失: " + comment,
                comment.contains("Dynamic state scope"));
    }

    /** tooltip 触发图标的 AX 名是通用的 Tooltip，不能压过抽取阶段给出的所属字段语义。 */
    @Test
    public void tooltipTriggerUsesNearbyNameHintInsteadOfGenericAxName() {
        CodegenEntry e = new CodegenEntry("button|tooltip#0", "button", "Tooltip",
                LocatorStrategy.ROLE, 105, "role=button[name=\"Tooltip\"]", "a.popover-tooltip", "", -1);
        e.withNameHint("Authentication code");

        Assert.assertEquals("authenticationCodeBtn", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** tooltip 关闭图标的 AX 名是通用的 Close tooltip，同样必须让位给所属字段语义（并并入动作词）。 */
    @Test
    public void tooltipCloseUsesNearbyNameHintInsteadOfGenericAxName() {
        CodegenEntry e = new CodegenEntry("button|close#0", "button", "Close tooltip",
                LocatorStrategy.ROLE, 105, "role=button[name=\"Close tooltip\"]", "a.tooltip-close", "", -1);
        e.withNameHint("Authentication code");

        Assert.assertEquals("authenticationCodeCloseBtn", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 没有邻近语义时仍保留旧行为，避免通用 tooltip 名被过滤后退化成 button。 */
    @Test
    public void genericTooltipNameSurvivesWithoutNearbyHint() {
        CodegenEntry e = new CodegenEntry("button|tooltip#0", "button", "Tooltip",
                LocatorStrategy.ROLE, 105, "role=button[name=\"Tooltip\"]", "a.popover-tooltip", "", -1);

        Assert.assertEquals("tooltipBtn", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /**
     * 同类通用控件名（不限 Tooltip/Close tooltip 字面量）都不得压过邻近语义；
     * 名字里带动作词（Close / Dismiss）时还要保留动作，否则「区域 + 控件」仍然分不清做什么。
     */
    @Test
    public void genericAffordanceNamesYieldToNearbyHint() {
        // 原名 → 期望字段名：无动作词的保持旧行为，有动作词的并入语义名
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("Tooltip icon", "authenticationCodeBtn");
        expected.put("Info button", "authenticationCodeBtn");
        expected.put("Close tooltip", "authenticationCodeCloseBtn");
        expected.put("Dismiss popover", "authenticationCodeDismissBtn");
        expected.put("CloseTooltip2", "authenticationCodeCloseBtn");

        for (Map.Entry<String, String> c : expected.entrySet()) {
            CodegenEntry e = new CodegenEntry("button|generic#0", "button", c.getKey(),
                    LocatorStrategy.ROLE, 105, "role=button[name=\"" + c.getKey() + "\"]", "button.icon", "", -1);
            e.withNameHint("Authentication code");

            Assert.assertEquals(c.getKey(), c.getValue(), CodegenFieldPlanner.baseFieldName(e, false));
        }
    }

    /** 超长 NLS 文案不再退化成 nlsItem14，而是用邻近表单语义命名。 */
    @Test
    public void longNlsTextUsesSemanticNameHint() {
        String longText = "The code is sent to the mobile phone number your have specified during enrolment.";
        CodegenEntry e = new CodegenEntry("generic|NLS_item_14#0", "generic", longText,
                LocatorStrategy.CSS, 530, "[data-i18n='NLS_item_14']", "[data-i18n='NLS_item_14']",
                "NLS_item_14", -1);
        e.withNameHint("Authentication code tooltip text");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(e), NLS, Map.of(), Set.of());

        Assert.assertEquals("authenticationCodeTooltipText", plan.fields.get(0).fieldName);
    }

    /** 表单说明 / 通知类名字要带语义后缀，而不是叫 businessLabel。 */
    @Test
    public void contextualLongTextHintsBecomeReadableNames() {
        CodegenEntry hint = new CodegenEntry("generic|NLS_item_13#0", "generic", "Please input the 6-digit code",
                LocatorStrategy.CSS, 530, "[data-i18n='NLS_item_13']", "[data-i18n='NLS_item_13']",
                "NLS_item_13", -1);
        hint.withNameHint("Authentication code hint text");
        CodegenEntry notice = new CodegenEntry("generic|NLS_item_15#0", "generic", "The username and password...",
                LocatorStrategy.CSS, 530, "[data-i18n='NLS_item_15']", "[data-i18n='NLS_item_15']",
                "NLS_item_15", -1);
        notice.withNameHint("Registration notice");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(hint, notice), NLS, Map.of(), Set.of());

        Assert.assertEquals("authenticationCodeHintText", plan.fields.get(0).fieldName);
        Assert.assertEquals("registrationNotice", plan.fields.get(1).fieldName);
    }

    /** 可读文本缺失时，有语义的 NLS key 作为中文环境兜底。 */
    @Test
    public void semanticNlsKeysSurviveWithoutReadableText() {
        Assert.assertEquals("userNameLabel", CodegenFieldPlanner.baseFieldName(entry("user_name", "label"), false));
        Assert.assertEquals("userNameInput", CodegenFieldPlanner.baseFieldName(entry("input_user_name", "textbox"), false));
        Assert.assertEquals("nextBtn", CodegenFieldPlanner.baseFieldName(entry("button_next", "button"), false));
        Assert.assertEquals("passwordHint", CodegenFieldPlanner.baseFieldName(entry("password_hint", "generic"), false));
        Assert.assertEquals("newPasswordRadioTitle",
                CodegenFieldPlanner.baseFieldName(entry("new_password_radio_title", "generic"), false));
        Assert.assertEquals("forgotUsernameBtn",
                CodegenFieldPlanner.baseFieldName(entry("forgot_username_button", "button"), false));
        Assert.assertEquals("pushAuthRadioLabel",
                CodegenFieldPlanner.baseFieldName(entry("push_auth_radio_label", "radio"), false));
    }

    /** 有语义的 NLS key 是语言无关候选，不限于中文环境。 */
    @Test
    public void semanticNlsKeyIsLanguageNeutral() {
        CodegenEntry e = new CodegenEntry("button|hint#0", "button", "", LocatorStrategy.CSS, 530,
                "#el0", "#el0", "forgot_username_button", -1);

        Assert.assertEquals("forgotUsernameBtn", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 纯结构 key 没有语义，不能用来命名。 */
    @Test
    public void structuralNlsKeysCannotNameFields() {
        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(entry("NLS_item_14", "generic"), false));
        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(entry("button_close", "button"), false));
    }

    /** 精炼过的 5 词提示应保留，不能被 raw name 的 4 词阈值误杀。 */
    @Test
    public void curatedFiveWordHintIsAccepted() {
        CodegenEntry e = new CodegenEntry("generic|hint#0", "generic", "", LocatorStrategy.CSS, 530,
                "#el0", "#el0", "", -1);
        e.withNameHint("Principal account number hint text");

        Assert.assertEquals("principalAccountNumberHintText", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 超过 6 词的整句提示，即使无其它来源也不能直接变成字段名。 */
    @Test
    public void sentenceLikeHintIsRejectedEverywhere() {
        CodegenEntry e = new CodegenEntry("generic|long#0", "generic", "", LocatorStrategy.CSS, 530,
                "#el0", "#el0", "", -1);
        e.withNameHint("Please input the 6-digit code that was sent to your mobile phone");

        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 提炼过的邻近提示胜出；同源 data-i18n key 也不能从选择器文本里溜进字段名。 */
    @Test
    public void curatedNearbyHintChallengesMultiTokenNlsKey() {
        String key = "hsbc_hk_business_express_hint_text";
        CodegenEntry e = new CodegenEntry("generic|broad#0", "generic", "", LocatorStrategy.CSS, 530,
                "[data-i18n='" + key + "']", "[data-i18n='" + key + "']", key, -1);
        e.withNameHint("Authentication code hint text");

        Assert.assertEquals("authenticationCodeHintText", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 没有 AX 关联名时，有业务语义的 CSS id 仍优于可能只是区块标题的邻近文案。 */
    @Test
    public void cssIdWinsOverNearbyTextHint() {
        CodegenEntry e = new CodegenEntry("radio|mobile#0", "radio", "", LocatorStrategy.CSS, 530,
                "#mobile_number", "#mobile_number", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("mobileNumberRadio", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** CSS id 自带驼峰时必须保留，不能被压成全小写（#logoHeader → logoheader 是历史缺陷）。 */
    @Test
    public void camelCaseCssIdKeepsItsCase() {
        CodegenEntry e = new CodegenEntry("generic|logo#0", "generic", "", LocatorStrategy.CSS, 530,
                "#logoHeader", "#logoHeader", "", -1);

        Assert.assertEquals("logoHeader", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 标题的整句 name 就是文案语义，应压过 h3.sub-title2:has(+ #x) 这类结构 CSS 名。 */
    @Test
    public void headingSentenceBeatsStructuralCssSelector() {
        CodegenEntry e = new CodegenEntry("heading|new#0", "heading", "New to online banking?",
                LocatorStrategy.ROLE, 530, "role=heading[name=\"New to online banking?\"]",
                "h3.sub-title2:has(+ #enrol-now)", "", -1);

        Assert.assertEquals("newToOnlineBankingTitle", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** DOM 结构型 selector 不是业务语义；key 的 token 与文案吻合时仍压过它。 */
    @Test
    public void structuralCssSelectorYieldsToCorroboratedNlsKey() {
        String key = "mobile_security_key";
        CodegenEntry e = new CodegenEntry("link|mobile#0", "link",
                "Replace security device with Mobile Security Key", LocatorStrategy.ROLE_WITH_NAME, 530,
                "role=link[name=Nls.t(\"" + key + "\")]",
                "#namecheck-right-heading-1 a[class*=\"sub-title4\"]", key, -1);

        Assert.assertEquals("mobileSecurityKeyLink", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 通道词 + 控件词是弱 id；有语义的邻近提示应压过它。 */
    @Test
    public void channelKindIdIsWeakAndYieldsToHint() {
        CodegenEntry e = new CodegenEntry("radio|mobile#1", "radio", "", LocatorStrategy.CSS, 530,
                "#security-input", "#security-input", "", -1);
        e.withNameHint("Push authentication");

        Assert.assertEquals("pushAuthenticationRadio", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** label 关联的 input 用 label 文本作语义主干，并按控件种类生成 xxxInput。 */
    @Test
    public void labelAssociatedInputUsesInputSuffix() {
        CodegenEntry e = new CodegenEntry("textbox|code#0", "textbox", "Authentication code",
                LocatorStrategy.ROLE, 530, "role=textbox[name=\"Authentication code\"]",
                "#form-input", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("authenticationCodeInput", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** radio 有 AX 关联名时，关联文本优先于泛化 id 和区块标题。 */
    @Test
    public void radioAssociatedNameWinsOverGenericId() {
        CodegenEntry e = new CodegenEntry("radio|push#0", "radio", "Push authentication",
                LocatorStrategy.ROLE, 530, "role=radio[name=\"Push authentication\"]",
                "#security-input", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("pushAuthenticationRadio", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** checkbox 有 AX 关联名时，label 文本优先于 form-input 这类泛化属性。 */
    @Test
    public void checkboxAssociatedNameWinsOverGenericId() {
        CodegenEntry e = new CodegenEntry("checkbox|remember#0", "checkbox", "Remember this device",
                LocatorStrategy.ROLE, 530, "role=checkbox[name=\"Remember this device\"]",
                "#form-input", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("rememberThisDeviceCheckbox", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** label[for] 解析出的 AX name 优先于属性；nameHint 只作为最后兜底。 */
    @Test
    public void labelAssociatedNameWinsOverGenericId() {
        CodegenEntry e = new CodegenEntry("label|code#0", "label", "Authentication code",
                LocatorStrategy.CSS, 530, "#field-input", "#field-input", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("authenticationCodeLabel", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** Label 没有 AX name 时，邻近提示兜底也必须生成 xxxLabel，而不是裸业务名。 */
    @Test
    public void labelHintFallbackStillGetsLabelSuffix() {
        CodegenEntry e = new CodegenEntry("label|code#0", "label", "", LocatorStrategy.CSS, 530,
                "#field-input", "#field-input", "", -1);
        e.withNameHint("Authentication code");

        Assert.assertEquals("authenticationCodeLabel", CodegenFieldPlanner.baseFieldName(e, false));
    }

    private static CodegenEntry entry(String nlsKey, String role) {
        return new CodegenEntry(role + "|" + nlsKey + "#0", role, "", LocatorStrategy.CSS, 530,
                "[" + nlsKey + "]", "[" + nlsKey + "]", nlsKey, -1);
    }

    /** aria-label 等语义属性也应优先于邻近文案。 */
    @Test
    public void ariaLabelWinsOverNearbyTextHint() {
        CodegenEntry e = new CodegenEntry("link|forgot#0", "link", "", LocatorStrategy.CSS, 530,
                "a[aria-label='Forgot username']", "a[aria-label='Forgot username']", "", -1);
        e.withNameHint("HSBC HK Business Express");

        Assert.assertEquals("forgotUsernameLink", CodegenFieldPlanner.baseFieldName(e, false));
    }

    /** 动态合并不是 tooltip 特判：下拉菜单选项同样按 show-menu 显示态合并。 */
    @Test
    public void dynamicStateMergeIsGenericBeyondTooltip() {
        CodegenEntry a = option("option|region#a", ".menu-a li.dropdown-option");
        CodegenEntry b = option("option|region#b", ".menu-b li.dropdown-option");
        b.withDynamicScopeCss("div[class*=\"show-menu\"] > li[class*=\"dropdown-option\"]");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(a, b), NLS, Map.of(), Set.of());

        Assert.assertEquals("同语义下拉选项只声明一个字段", 1, plan.fields.size());
        Assert.assertTrue("应使用捕获到的动态显示态作用域",
                plan.fields.get(0).annotation.contains("show-menu"));
        Assert.assertEquals(2, plan.actionFields.size());
    }

    /** 动态组按组内共性命名，不让第一条的偶然提示代表整组。 */
    @Test
    public void dynamicGroupNameUsesMajoritySemantic() {
        CodegenEntry a = cjkOption("option|region#a");
        a.withNameHint("Stale first item");
        CodegenEntry b = cjkOption("option|region#b");
        b.withNameHint("Region option");
        b.withDynamicScopeCss("div[class*=\"show-menu\"] > li.dropdown-option");
        CodegenEntry c = cjkOption("option|region#c");
        c.withNameHint("Region option");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(a, b, c), NLS, Map.of(), Set.of());

        Assert.assertEquals(1, plan.fields.size());
        Assert.assertEquals("regionOption", plan.fields.get(0).fieldName);
    }

    /**
     * 现场页面（register 表单）：11 个 tooltip 共用 {@code a.tooltip-close}，只有当前展开的那个带
     * {@code show-tooltip}。关闭按钮是图标控件，{@code button_close="Close"} 不能当 role 定位键
     * （名字是 "Close tooltip"），因此条目落到 CSS；此时必须采用页面侧已证唯一的 scoped CSS，
     * 否则会生成 {@code PageElementList(a.tooltip-close)}，{@code get(0)} 点到别的 tooltip 的关闭按钮。
     */
    @Test
    public void iconCloseButtonUsesVerifiedScopeInsteadOfBareMultiMatchCss() {
        CodegenEntry e = new CodegenEntry("button|Close tooltip#0", "button", "Close tooltip",
                LocatorStrategy.ROLE, 105, "role=button[name=\"Close tooltip\"]",
                "a.tooltip-close", null, 0, List.of(), List.of(), 11, "a", false, 1,
                false, false, "div[class*=\"show-tooltip\"] > a.tooltip-close");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(e), NLS, Map.of(), Set.of());

        Assert.assertEquals(1, plan.fields.size());
        Assert.assertFalse("多命中的裸 CSS 不能生成成列表", plan.fields.get(0).isList);
        Assert.assertEquals("PageElement", plan.fields.get(0).fieldType);
        Assert.assertEquals("@Element(\"div[class*='show-tooltip'] > a.tooltip-close\")",
                plan.fields.get(0).annotation);
    }

    private static CodegenEntry cjkOption(String sigKey) {
        return new CodegenEntry(sigKey, "option", "地区", LocatorStrategy.ROLE, 105,
                "role=option[name=\"地区\"]", "#el0", "region_option", -1,
                List.of(), List.of(), 1, "li", false, 1, false, false, "#el0");
    }

    private static CodegenEntry option(String sigKey, String scopedCss) {
        return new CodegenEntry(sigKey, "option", "Select region", LocatorStrategy.ROLE, 105,
                "role=option[name=\"Select region\"]", "li.dropdown-option", "region_option", -1,
                List.of(), List.of(), 1, "li", false, 1, false, false, scopedCss);
    }

    private static CodegenEntry close(String sigKey, String scopedCss) {
        String css = "a.tooltip-close";
        return new CodegenEntry(sigKey, "button", "Close tooltip", LocatorStrategy.ROLE, 105,
                "role=button[name=\"Close tooltip\"]", css, "button_close", -1,
                List.of(), List.of(), 1, "a", false, 1, false, false, scopedCss);
    }
}
