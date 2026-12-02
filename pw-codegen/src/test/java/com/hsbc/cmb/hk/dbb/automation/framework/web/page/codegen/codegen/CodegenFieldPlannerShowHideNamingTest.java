package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;

/** 多个 show/hide 按钮同 role+name 时，字段名必须从作用域结构锚点派生而非序号。 */
public class CodegenFieldPlannerShowHideNamingTest {

    private static CodegenEntry button(String label, String css) {
        return new CodegenEntry("button|show password button#" + label, "button",
                "show password button", LocatorStrategy.CSS, 530, css, css, "", -1);
    }

    @Test
    public void duplicateShowHideButtonsGetStructuralNames() {
        List<CodegenEntry> entries = List.of(
                button("np", ".input-group:has(> #new-password) button:has([data-i18n='reset_password_21'])"),
                button("rp", ".input-group:has(> #retype-password) button:has([data-i18n='reset_password_21'])"),
                button("a1", ".input-group:has(> #answer-1) button:has([data-i18n='reset_password_21'])"),
                button("ca2", ".input-group:has(> #confirm-answer-2) button:has([data-i18n='reset_password_21'])"));

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(entries, null, Map.of());

        Assert.assertEquals(4, plan.fields.size());
        Assert.assertEquals("newPasswordShowPasswordButton", plan.fields.get(0).fieldName);
        Assert.assertEquals("retypePasswordShowPasswordButton", plan.fields.get(1).fieldName);
        Assert.assertEquals("answer1ShowPasswordButton", plan.fields.get(2).fieldName);
        Assert.assertEquals("confirmAnswer2ShowPasswordButton", plan.fields.get(3).fieldName);
    }

    @Test
    public void uniqueFieldKeepsItsOriginalName() {
        List<CodegenEntry> entries = List.of(
                button("np", ".input-group:has(> #new-password) button:has([data-i18n='reset_password_21'])"));

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(entries, null, Map.of());

        Assert.assertEquals("showPasswordButton", plan.fields.get(0).fieldName);
    }

    /**
     * 锚点不一定在 {@code :has(...)} 里——scorer 已复核 CSS 唯一（count==1），
     * 整条 CSS 中的稳定 id/name 都是可靠的区分证据；show/hide 都要覆盖。
     */
    @Test
    public void duplicateButtonsUseStableAnchorAnywhereInCss() {
        CodegenEntry np = button("np", "#new-password-group button[data-i18n='reset_password_21']");
        CodegenEntry rp = button("rp", "#retype-password-group button[data-i18n='reset_password_21']");

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(np, rp), null, Map.of());

        Assert.assertEquals(2, plan.fields.size());
        Assert.assertEquals("newPasswordGroupShowPasswordButton", plan.fields.get(0).fieldName);
        Assert.assertEquals("retypePasswordGroupShowPasswordButton", plan.fields.get(1).fieldName);
    }

    /**
     * 祖先 :has() 里的 testid 是关系锚点，不能污染字段名。
     * Log on 按钮的 CSS 带 .layout-header:has([data-testid='Icon-StatusInformationLight'])，
     * 名字必须来自自身的 name/nlsKey，而不是祖先图标的 testid。
     */
    @Test
    public void ancestorHasTestidDoesNotPolluteFieldName() {
        CodegenEntry logon = new CodegenEntry("button|logon#0", "button", "Log on",
                LocatorStrategy.ROLE_WITH_NAME, 530,
                "role=button[name=Nls.t(\"button_logon\")]",
                ".layout-header:has([data-testid='Icon-StatusInformationLight']) "
                        + "button:has([data-i18n='button_logon'])",
                "button_logon", -1);

        String name = CodegenFieldPlanner.baseFieldName(logon, false);
        Assert.assertFalse("祖先图标 testid 不得进入字段名: " + name,
                name.toLowerCase(java.util.Locale.ROOT).contains("statusinformationlight"));
        Assert.assertEquals("logOnBtn", name);
    }

    /** 祖先段的普通属性选择器（非 :has）同样是关系锚点，不能污染目标命名。 */
    @Test
    public void ancestorPlainAttributeDoesNotPolluteFieldName() {
        CodegenEntry ok = new CodegenEntry("button|ok#0", "button", "OK",
                LocatorStrategy.CSS, 530, "css=button",
                ".header[data-testid='Icon-StatusInformationLight'] button[data-testid='Icon-ChevronUp']",
                "", -1);
        String name = CodegenFieldPlanner.baseFieldName(ok, false);
        Assert.assertFalse("祖先 data-testid 不得进入字段名: " + name,
                name.toLowerCase(java.util.Locale.ROOT).contains("statusinformationlight"));
    }

    /** data-testid 是测试锚点，不是业务语义：祖先和目标的 testid 都不进入变量名。 */
    @Test
    public void duplicateButtonsDoNotUseAnyDataTestidAsFieldName() {
        String css = ".layout-header:has([data-testid=\"Icon-StatusInformationLight\"]) "
                + "button:has([data-testid=\"Icon-ChevronUp\"])";
        CodegenEntry first = new CodegenEntry("button|chevron#1", "button", "",
                LocatorStrategy.CSS, 530, css, css, "", -1);
        CodegenEntry second = new CodegenEntry("button|chevron#2", "button", "",
                LocatorStrategy.CSS, 530, css, css, "", -1);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(first, second), null, Map.of());

        // 两条拾取的最终定位器完全相同 ⇒ 运行期是同一个元素，只声明一个字段。
        Assert.assertEquals(1, plan.fields.size());
        Assert.assertEquals("button", plan.fields.get(0).fieldName);
        String lower = plan.fields.get(0).fieldName.toLowerCase(java.util.Locale.ROOT);
        Assert.assertFalse("testid 不得进入变量名: " + plan.fields.get(0).fieldName,
                lower.contains("testid") || lower.contains("statusinformationlight")
                        || lower.contains("chevron"));
    }

    /**
     * 同一最终定位器的多个拾取（典型：同一颗 header 按钮跨语言页各点一次）合并成一个字段，
     * 名字取首条，被并掉的那条写进 REVIEW 注释——不能出现「同一 CSS、两个互相矛盾的名字」。
     */
    @Test
    public void sameLocatorPicksShareOneFieldName() {
        String css = ".layout-header:has([data-testid=\"Icon-StatusInformationLight\"]) "
                + "button:has([data-testid=\"Icon-ChevronUp\"])";
        CodegenEntry changeLanguage = new CodegenEntry("button|Change language#0", "button",
                "Change language", LocatorStrategy.CSS, 530, css, css, "", -1);
        CodegenEntry next = new CodegenEntry("button|Next#0", "button",
                "Next", LocatorStrategy.CSS, 530, css, css, "", -1);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(changeLanguage, next), null, Map.of());

        Assert.assertEquals(1, plan.fields.size());
        Assert.assertEquals("changeLanguageBtn", plan.fields.get(0).fieldName);
        // 动作仍然逐条保留（用户确实点了两次），但都指向同一个字段。
        Assert.assertEquals(2, plan.actionFields.size());
        Assert.assertEquals("changeLanguageBtn", plan.actionFields.get(1).fieldName);
        Assert.assertNotNull("合并必须留下 REVIEW 说明", plan.fields.get(0).comment);
        Assert.assertTrue("注释要写明被并掉的另一条: " + plan.fields.get(0).comment,
                plan.fields.get(0).comment.contains("nextBtn"));
        Assert.assertTrue(plan.fields.get(0).comment.contains("same locator"));
    }

    /** 定位器不同（哪怕只差作用域）就是不同字段，合并不能误伤。 */
    @Test
    public void differentLocatorsStaySeparateFields() {
        String header = ".layout-header:has([data-testid=\"Icon-StatusInformationLight\"]) "
                + "button:has([data-testid=\"Icon-ChevronUp\"])";
        String footer = ".layout-footer:has([data-testid=\"Icon-StatusInformationLight\"]) "
                + "button:has([data-testid=\"Icon-ChevronUp\"])";
        CodegenEntry first = new CodegenEntry("button|Change language#0", "button",
                "Change language", LocatorStrategy.CSS, 530, header, header, "", -1);
        CodegenEntry second = new CodegenEntry("button|Next#0", "button",
                "Next", LocatorStrategy.CSS, 530, footer, footer, "", -1);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(first, second), null, Map.of());

        Assert.assertEquals(2, plan.fields.size());
        Assert.assertEquals("changeLanguageBtn", plan.fields.get(0).fieldName);
        Assert.assertEquals("nextBtn", plan.fields.get(1).fieldName);
    }

    /** 目标元素自身的 data-testid 也不能作为命名来源。 */
    @Test
    public void targetDataTestidIsNotUsedAsFieldName() {
        String css = "button[data-testid=\"submit-primary\"]";
        CodegenEntry e = new CodegenEntry("button|submit#0", "button", "",
                LocatorStrategy.CSS, 530, css, css, "", -1);

        String name = CodegenFieldPlanner.baseFieldName(e, false);
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        Assert.assertFalse("目标 data-testid 不得进入字段名: " + name,
                lower.contains("testid") || lower.contains("submitprimary"));
    }

    /** hide 按钮保持 role strategy（roleHits=1）时也必须从结构锚点命名，不能只靠序号。 */
    @Test
    public void roleStrategyHideButtonsGetStructuralNames() {
        CodegenEntry hide1 = new CodegenEntry("button|hide password button#h1", "button",
                "hide password button", LocatorStrategy.ROLE_WITH_NAME, 530,
                "role=button[name=Nls.t(\"reset_password_18\")]",
                ".input-group:has(> #new-password) button:has([data-i18n='reset_password_21'])",
                "reset_password_18", -1);
        CodegenEntry hide2 = new CodegenEntry("button|hide password button#h2", "button",
                "hide password button", LocatorStrategy.ROLE_WITH_NAME, 530,
                "role=button[name=Nls.t(\"reset_password_18\")]",
                ".input-group:has(> #retype-password) button:has([data-i18n='reset_password_21'])",
                "reset_password_18", -1);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(hide1, hide2), null, Map.of());

        Assert.assertEquals(2, plan.fields.size());
        Assert.assertEquals("newPasswordHidePasswordButton", plan.fields.get(0).fieldName);
        Assert.assertEquals("retypePasswordHidePasswordButton", plan.fields.get(1).fieldName);
    }
}
