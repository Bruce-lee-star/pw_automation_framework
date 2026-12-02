package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 字段命名规范契约（用户 2026-11-15 定稿）：
 * 按钮 {@code xxxBtn}、输入 {@code xxxInput}、链接 {@code xxxLink}、label {@code xxxLabel}、
 * 单选 {@code xxxRadio}、复选 {@code xxxCheckbox}、开关 {@code xxxSwitch}、页签 {@code xxxTab}、
 * 菜单项 {@code xxxMenuItem}、选项 {@code xxxOption}，标题按层级 {@code xxxTitle} / {@code xxxSubtitle}。
 *
 * <p>判定顺序是<b>角色优先、标签兜底</b>：同一个 {@code <input>} 可能是按钮 / 单选框 / 复选框 / 文本框，
 * 只看标签无法区分；AX 角色才是运行期 {@code getByRole} 用的同一套语义。
 *
 * <p>同时锁死三类「不要叠加后缀」的边界（否则产物会退化成 {@code buttonBtn} / {@code privacyLinkLink}）：
 * 名字本身就是角色名、名字已带该后缀、兜底名 {@code element}。
 */
public class CodegenFieldNamingTest {

    private static CodegenEntry entry(String role, String name, String tag, int index) {
        return new CodegenEntry(role + "|" + name + "#" + index, role, name, "ROLE", 100,
                "role=" + role, "#el" + index, null, index, List.of(), List.of(), 1, tag);
    }

    /** 规划后按输入顺序取字段名（plan 保序）。 */
    private static List<String> fieldNames(CodegenEntry... entries) {
        List<CodegenEntry> es = new ArrayList<>(List.of(entries));
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(es, new String[]{}, Map.of());
        List<String> names = new ArrayList<>();
        for (CodegenFieldSpec f : plan.fields) names.add(f.fieldName);
        return names;
    }

    @Test
    public void kindSuffixFollowsRoleNotTag() {
        // 同为 <input>：按钮 / 单选框 / 复选框 / 文本框必须各自不同后缀
        List<String> names = fieldNames(
                entry("button", "Continue", "button", 0),
                entry("radio", "Physical Security Device", "input", 1),
                entry("checkbox", "Remember me", "input", 2),
                entry("textbox", "User name", "input", 3),
                entry("link", "Privacy and Security", "a", 4),
                entry("label", "Mobile number", "label", 5));

        Assert.assertEquals(List.of("continueBtn", "physicalSecurityDeviceRadio", "rememberMeCheckbox",
                "userNameInput", "privacyAndSecurityLink", "mobileNumberLabel"), names);
    }

    @Test
    public void headingSuffixReflectsLevel() {
        List<String> names = fieldNames(
                entry("heading", "Reset Password", "h1", 0),
                entry("heading", "Please select one of the methods", "h2", 1),
                entry("heading", "Terms and conditions", "h3", 2));

        Assert.assertEquals(List.of("resetPasswordTitle", "pleaseSelectOneOfTheMethodsTitle",
                "termsAndConditionsSubtitle"), names);
    }

    /** 整句 name 只对标题/正文有意义，交互控件应退到角色兜底。 */
    @Test
    public void sentenceNameIsNotUsedForInteractiveControl() {
        List<String> names = fieldNames(
                entry("button", "Please input the 6-digit code", "button", 0));

        Assert.assertEquals(List.of("button"), names);
    }

    /** 角色兜底名本身已是角色词 ⇒ 不再叠加后缀（{@code button} 而不是 {@code buttonBtn}）。 */
    @Test
    public void roleWordBaseNameIsNotSuffixedTwice() {
        // 中文名转不出 ASCII ⇒ 顺延到角色名
        List<String> names = fieldNames(entry("button", "保存", "button", 0));

        Assert.assertEquals(List.of("button"), names);
    }

    /** 名字已带同后缀 ⇒ 不重复（{@code privacyLink} 而不是 {@code privacyLinkLink}）。 */
    @Test
    public void existingSuffixIsNotDuplicated() {
        List<String> names = fieldNames(
                entry("link", "Privacy link", "a", 0),
                entry("textbox", "User input", "input", 1));

        Assert.assertEquals(List.of("privacyLink", "userInput"), names);
    }

    /** 同类词抑制，跨种类不抑制：button  named "Privacy link" 必须仍是 xxxBtn。 */
    @Test
    public void kindSuffixIsSuppressedOnlyForSameKind() {
        List<String> names = fieldNames(
                entry("button", "Privacy link", "button", 0),
                entry("button", "Continue button", "button", 1),
                entry("radio", "Push auth radio", "input", 2));

        Assert.assertEquals(List.of("privacyLinkBtn", "continueButton", "pushAuthRadio"), names);
    }

    /** 非表单类交互控件同样要有形态词：缺后缀时同类元素只能靠序号区分。 */
    @Test
    public void interactiveRolesGetTheirOwnKindSuffix() {
        List<String> names = fieldNames(
                // 页签常写成 <a href="#tab1">：形态必须来自 role=tab，不能被标签兜底成 Link
                entry("tab", "HSBC App", "a", 0),
                entry("menuitem", "Manage devices", "li", 1),
                entry("option", "Hong Kong", "li", 2),
                entry("treeitem", "Retail Banking", "div", 3),
                entry("slider", "Transfer amount", "input", 4),
                entry("progressbar", "Uploading files", "div", 5));

        Assert.assertEquals(List.of("hsbcAppTab", "manageDevicesMenuItem", "hongKongOption",
                "retailBankingTreeItem", "transferAmountSlider", "uploadingFilesProgressBar"), names);
    }

    /** switch 是独立形态：Playwright 有 AriaRole.SWITCH，叫 Checkbox 会描述错控件。 */
    @Test
    public void switchIsNotCheckbox() {
        List<String> names = fieldNames(
                entry("switch", "Remember device", "input", 0),
                entry("checkbox", "Remember me", "input", 1));

        Assert.assertEquals(List.of("rememberDeviceSwitch", "rememberMeCheckbox"), names);
    }

    /** 角色未知（generic / 缺失）时标签兜底仍生效，历史载荷不丢形态。 */
    @Test
    public void unknownRoleStillFallsBackToTag() {
        List<String> names = fieldNames(
                entry("generic", "Privacy and Security", "a", 0),
                entry("", "Continue", "button", 1));

        Assert.assertEquals(List.of("privacyAndSecurityLink", "continueBtn"), names);
    }

    /** 新形态词同样遵守「名字已带本族词不叠加」。 */
    @Test
    public void newKindsDoNotDuplicateTheirOwnWord() {
        List<String> names = fieldNames(
                entry("tab", "HSBC app tab", "a", 0),
                entry("option", "Hong Kong option", "li", 1),
                entry("menuitem", "Menu item", "li", 2));

        Assert.assertEquals(List.of("hsbcAppTab", "hongKongOption", "menuItem"), names);
    }

    /** 角色词兜底名本身不能加后缀，否则会得到 tabTab。 */
    @Test
    public void roleWordBaseIsNotSuffixedForNewKinds() {
        Assert.assertEquals("tab", CodegenFieldPlanner.baseFieldName(entry("tab", "选项卡", "a", 0), true));
    }

    /** 弹窗容器被拾取时要能看出它是弹框，而不是又一个同名文案。 */
    @Test
    public void dialogContainerGetsDialogSuffix() {
        List<String> names = fieldNames(
                entry("dialog", "Forgot username", "div", 0),
                entry("alertdialog", "Session expired", "div", 1));

        Assert.assertEquals(List.of("forgotUsernameDialog", "sessionExpiredDialog"), names);
    }

    /** 短 token id 没有业务语义，不能压过角色兜底；有语义的 id 仍可命名。 */
    @Test
    public void weakIdIsJudgedBySemanticTokens() {
        CodegenEntry shortId = new CodegenEntry("textbox|中文#0", "textbox", "中文", "ROLE", 100,
                "role=textbox", "#u", null, 0);
        CodegenEntry semanticId = new CodegenEntry("textbox|中文#1", "textbox", "中文", "ROLE", 100,
                "role=textbox", "#user_name", null, 1);

        Assert.assertEquals("textbox", CodegenFieldPlanner.baseFieldName(shortId, true));
        Assert.assertEquals("userNameInput", CodegenFieldPlanner.baseFieldName(semanticId, true));
    }

    /** 角色兜底命名不随 NLS 配置漂移：无 key 的 CJK 按钮仍应命名为 button。 */
    @Test
    public void roleFallbackDoesNotDependOnNlsConfig() {
        CodegenEntry e = new CodegenEntry("button|保存#0", "button", "保存", "ROLE", 100,
                "role=button", "#el0", null, 0);
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(e), new String[]{"nls/login.json"}, Map.of());

        Assert.assertEquals("button", plan.fields.get(0).fieldName);
    }

    /**
     * 通用动作词（Close / Dismiss）必须并入邻近语义，而不是只按邻近标题取名后靠序号区分。
     *
     * <p>现场：NLS {@code forgot_username_button = "Close"} 的弹窗关闭按钮，邻近语义是弹窗标题
     * "Forgot username"。只按邻近语义命名会与真正的 Forgot username 按钮撞成
     * {@code forgotUsernameBtn} / {@code forgotUsernameBtn2}；并入动作词后两者各自可读：
     * {@code forgotUsernameBtn} / {@code forgotUsernameCloseBtn}。
     */
    @Test
    public void genericActionMergesIntoNearbyContextInsteadOfNumbering() {
        CodegenEntry forgot = entry("button", "Forgot username", "button", 0);
        CodegenEntry close = entry("button", "Close", "button", 1);
        close.withNameHint("Forgot username");

        Assert.assertEquals(List.of("forgotUsernameBtn", "forgotUsernameCloseBtn"),
                fieldNames(forgot, close));
    }

    /** 弱 id 在任何路径都不能泄漏成字段名；[id="el0"] 与 #el0 行为一致。 */
    @Test
    public void weakSelectorNeverLeaksAsFieldName() {
        CodegenEntry hashId = new CodegenEntry("generic|el0#0", "generic", "", "CSS", 530,
                "#el0", "#el0", null, 0);
        CodegenEntry attrId = new CodegenEntry("generic|el0#1", "generic", "", "CSS", 530,
                "[id=\"el0\"]", "[id=\"el0\"]", null, 1);

        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(hashId, false));
        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(attrId, false));
    }

    /**
     * 框架运行时 id 同样不能命名，哪怕它含 {@code input} / {@code mat} 这类看着像语义的 token。
     *
     * <p>{@code mat-input-3}、{@code :r1:}、{@code css-1a2b3c} 的序号每次渲染都可能变：
     * 写进字段名后名字与元素永久错位，评审还会把它当成业务字段。判据与定位器侧同一份
     * {@code SelectorStability}（不另造正则族）。
     */
    @Test
    public void generatedIdTokensNeverBecomeFieldNames() {
        Assert.assertEquals("element", CodegenFieldPlanner.selectorLabel("#mat-input-3"));
        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(new CodegenEntry(
                "generic|#0", "generic", "", "CSS", 530, "#mat-input-3", "#mat-input-3", null, 0), false));
        Assert.assertEquals("element", CodegenFieldPlanner.baseFieldName(new CodegenEntry(
                "generic|#1", "generic", "", "CSS", 530, "[id=\"css-1a2b3c\"]",
                "[id=\"css-1a2b3c\"]", null, 1), false));
        // 稳定的语义 id 仍照旧参与命名（判据只排除生成值，不误杀语义值）。
        Assert.assertEquals("userNameInput", CodegenFieldPlanner.baseFieldName(new CodegenEntry(
                "textbox|中文#9", "textbox", "中文", "ROLE", 100, "role=textbox",
                "#user_name", null, 9), true));
    }

    /** HSBC 模板通知 id 的私有前缀不进字段名：使用更精确的业务段 inputPageDefaultNotification。 */
    @Test
    public void templateNotificationIdUsesSemanticPartAsFieldName() {
        CodegenEntry hashId = new CodegenEntry("generic|#0", "generic", "", "CSS", 530,
                "#_n_inputPageDefaultNotification", "#_n_inputPageDefaultNotification", null, 0);
        CodegenEntry attrId = new CodegenEntry("generic|#1", "generic", "", "CSS", 530,
                "[id=\"_n_inputPageDefaultNotification\"]", "[id=\"_n_inputPageDefaultNotification\"]", null, 1);

        Assert.assertEquals("inputPageDefaultNotification",
                CodegenFieldPlanner.baseFieldName(hashId, false));
        Assert.assertEquals("inputPageDefaultNotification",
                CodegenFieldPlanner.baseFieldName(attrId, false));
        Assert.assertEquals("inputPageDefaultNotification",
                CodegenFieldPlanner.selectorLabel("#_n_inputPageDefaultNotification"));

        // 同类模板私有前缀同样剥离，不绑定 _n_ 字面量。
        CodegenEntry review = new CodegenEntry("generic|#2", "generic", "", "CSS", 530,
                "#_p_reviewPageDefaultNotification", "#_p_reviewPageDefaultNotification", null, 2);
        Assert.assertEquals("reviewPageDefaultNotification",
                CodegenFieldPlanner.baseFieldName(review, false));
    }

    /** 角色兜底命名只看 role 本身，CSS 策略的按钮也不该退化成 element。 */
    @Test
    public void roleNamingDoesNotDependOnLocatorStrategy() {
        CodegenEntry e = new CodegenEntry("button|保存#0", "button", "保存", "CSS", 530,
                "#el0", "#el0", null, 0);
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(e), new String[]{"nls/login.json"}, Map.of());

        Assert.assertEquals("button", plan.fields.get(0).fieldName);
    }

    /**
     * 同名不同元素（不是一组：sigKey 的 base 不同）⇒ 去重追加序号，且序号在后缀之后
     * （{@code continueBtn2}，而不是 {@code continue2Btn}）。
     *
     * <p>两个 {@code button|Continue#n} 会因「同 base-sig + 互异序号」被判成一组（合成一个
     * {@code PageElementList}），不是本用例要覆盖的命名去重路径，故用不同 base。
     */
    @Test
    public void duplicateNamesKeepSuffixBeforeCounter() {
        CodegenEntry byName = entry("button", "Continue", "button", 0);
        CodegenEntry second = new CodegenEntry("button|other#1", "button", "Continue", "ROLE", 100,
                "role=button", "#other", null, 1, List.of(), List.of(), 1, "button");

        Assert.assertEquals(List.of("continueBtn", "continueBtn2"), fieldNames(byName, second));
    }

    /** 非交互元素（div / span / img）不加后缀：字段名本身来自业务文案，加 Div/Span 只是噪声。 */
    @Test
    public void nonInteractiveElementsHaveNoSuffix() {
        List<String> names = fieldNames(
                entry("generic", "Notification banner", "div", 0),
                entry("img", "Bank logo", "img", 1));

        Assert.assertEquals(List.of("notificationBanner", "bankLogo"), names);
    }

    /**
     * 目标段只剩裸标签时不能拿来命名。
     *
     * <p>两种现场形态：{@code a:has(span[data-i18n="…"])} 剥掉数据属性后剩 {@code a}；结构链
     * {@code nav > ul > li:nth-of-type(1) > a} 的目标段也只有 {@code a}。旧实现直接把 {@code a}
     * 当基名，叠加 Link 后缀得到 {@code aLink}（2026-11-27 现场：页脚 Privacy and Security 链接）。
     * 正确做法是顺延到 NLS key / 邻近提示 / 角色兜底。
     */
    @Test
    public void bareTagTargetIsNotUsedAsFieldName() {
        String longName = "Privacy and Security Privacy and Security. This link will open in a new window.";
        CodegenEntry withKey = new CodegenEntry("link|Privacy and Security…#0", "link", longName,
                "CSS", 530, "a:has(span[data-i18n='footer_privacy_link'])",
                "a:has(span[data-i18n='footer_privacy_link'])", "Privacy and Security footer", 0);
        CodegenEntry structural = new CodegenEntry("link|Privacy and Security…#1", "link", longName,
                "CSS", 530, "nav > ul > li:nth-of-type(1) > a",
                "nav > ul > li:nth-of-type(1) > a", "", 1);
        CodegenEntry positional = new CodegenEntry("link|Privacy and Security…#2", "link", longName,
                "CSS", 530, "a:nth-of-type(3)", "a:nth-of-type(3)", "", 2);

        Assert.assertEquals("privacyAndSecurityFooterLink",
                CodegenFieldPlanner.baseFieldName(withKey, false));
        Assert.assertNotEquals("aLink", CodegenFieldPlanner.baseFieldName(structural, true));
        Assert.assertEquals("link", CodegenFieldPlanner.baseFieldName(structural, true));
        // 带伪类的裸标签同样是残渣：a:nth-of-type(3) 不能变成 aNthOfType3Link
        Assert.assertEquals("link", CodegenFieldPlanner.baseFieldName(positional, true));
    }
}
