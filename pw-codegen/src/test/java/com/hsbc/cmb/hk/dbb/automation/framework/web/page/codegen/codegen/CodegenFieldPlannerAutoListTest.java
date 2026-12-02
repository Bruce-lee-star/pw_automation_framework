package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;

/**
 * 「集合项自动成组」（{@link CodegenEntry#autoList}）的生成契约。
 *
 * <p>两种成组来源的序号语义完全不同，绝不能混用：
 * <ul>
 *   <li><b>多次拾取 / 面板标记</b>：{@code index} 只是组内成员序号 ⇒ 产物沿用 {@code get(0)}；</li>
 *   <li><b>自动成组</b>（目标是 ARIA 集合里的一项）：{@code index} 是<b>用户实际点的那一项</b>
 *       ⇒ 产物必须是 {@code get(index)}，否则回放会点错选项（密保问题点第 5 题却回放成第 1 题）。</li>
 * </ul>
 */
public class CodegenFieldPlannerAutoListTest {

    private static final String GROUP_CSS = "ul[aria-labelledby=\"label_sq1\"] > li[role=\"option\"]";

    /** 自动成组：PageElementList + get(4)（用户点的是第 5 个选项）。 */
    @Test
    public void autoListTargetsThePickedItem() {
        CodegenEntry e = new CodegenEntry("option|Name a memorable city or country#4", "option",
                "Name a memorable city or country", LocatorStrategy.CSS, 500, GROUP_CSS, GROUP_CSS,
                null, 4, List.of(), List.of(), 10, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE, true);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of());

        CodegenFieldSpec f = plan.fields.get(0);
        Assert.assertEquals("PageElementList", f.fieldType);
        Assert.assertTrue(f.isList);
        Assert.assertEquals("组内序号必须原样带出", 4, f.listIndex);
        Assert.assertEquals("get(4).click()", "get(4).click()", f.action);
        Assert.assertEquals("get(4).isVisible()", "get(4).isVisible()", f.assertion);
        Assert.assertTrue("注解必须是命中整组的 CSS", f.annotation.contains("label_sq1"));
        Assert.assertFalse("自动成组不该出现「只作用 get(0)」的 TODO",
                f.comment != null && f.comment.contains("get(0) only"));
        Assert.assertTrue("产物注释应写明 get(n) 的来历: " + f.comment,
                f.comment != null && f.comment.contains("get(4)"));
    }

    /**
     * 自动成组优先于计数：整组定位器在拾取瞬间可能因懒渲染数到 0 个，
     * 但「目标是集合里的一项」这个语义本身就该出 {@code PageElementList}。
     */
    @Test
    public void autoListStaysAListEvenWhenCountIsNotPositive() {
        CodegenEntry e = new CodegenEntry("option|Country#2", "option", "Country",
                LocatorStrategy.CSS, 500, GROUP_CSS, GROUP_CSS, null, 2, List.of(), List.of(), 0,
                "li", false, CodegenEntry.ROLE_HITS_NOT_APPLICABLE, true);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of());

        CodegenFieldSpec f = plan.fields.get(0);
        Assert.assertEquals("PageElementList", f.fieldType);
        Assert.assertEquals("get(2).click()", f.action);
    }

    /**
     * 两个<b>不同集合</b>里名字相同的选项不得并成一个字段。
     *
     * <p>旧判据只看 {@code role|name} 基座：两个下拉里都有的 "Yes" 会被当成一组，共用第一个下拉的
     * 定位器，且第二个动作因「一组只出一行」被丢掉——用户点过的那一步静默消失。
     */
    @Test
    public void sameNamedItemsInDifferentCollectionsAreNotMerged() {
        CodegenEntry first = autoItem("Yes", 1, "#q1 > li");
        CodegenEntry second = autoItem("Yes", 3, "#q2 > li");

        CodegenFieldPlanner.Plan plan =
                CodegenFieldPlanner.plan(List.of(first, second), new String[]{}, Map.of());

        Assert.assertEquals("两个集合各自一组，不得合并", 2, plan.fields.size());
        Assert.assertEquals("get(1).click()", plan.fields.get(0).action);
        Assert.assertEquals("get(3).click()", plan.fields.get(1).action);
        Assert.assertTrue(plan.fields.get(0).annotation.contains("#q1"));
        Assert.assertTrue(plan.fields.get(1).annotation.contains("#q2"));
    }

    /**
     * 两个不同容器里的同名按钮：一个 role 命中多回退成 CSS、一个保留 role（导航兜底恢复）。
     * 定位器不同 ⇒ 不得被 base-sig 误并成一个 PageElementList，否则后一个字段被 emittedListGroups
     * 跳过——用户看到的就是「两个 Continue 只生成一个」。
     */
    @Test
    public void sameNameDifferentLocatorsKeepBothFields() {
        CodegenEntry cssFallback = new CodegenEntry("button|Continue#0", "button", "Continue",
                LocatorStrategy.CSS, 500,
                ".page:has([data-i18n=\"title_triage\"]) button.float-right",
                ".page:has([data-i18n=\"title_triage\"]) button.float-right",
                "button_continue", 0, List.of(), List.of(), 1, "button", false);
        CodegenEntry roleKept = new CodegenEntry("button|Continue#1", "button", "Continue",
                LocatorStrategy.ROLE, 105,
                "role=button[name=Nls.t(\"button_continue\")]", "button.float-right",
                "button_continue", 1, List.of(), List.of(), 1, "button", false, 1);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(cssFallback, roleKept), new String[]{}, Map.of());

        Assert.assertEquals("两个独立元素 ⇒ 两个字段", 2, plan.fields.size());
        Assert.assertEquals("PageElement", plan.fields.get(0).fieldType);
        Assert.assertEquals("PageElement", plan.fields.get(1).fieldType);
    }

    /** 真·同组的成员（同定位器、index 互异）仍须合成一个 PageElementList，防止修复误伤正常成组。 */
    @Test
    public void sameNameSameLocatorStillGroupsIntoOneField() {
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(member(0), member(1)), new String[]{}, Map.of());

        Assert.assertEquals("同定位器的两个成员 ⇒ 一个 List 字段", 1, plan.fields.size());
        Assert.assertEquals("PageElementList", plan.fields.get(0).fieldType);
    }

    /** 同一集合里点了两次：两个动作都必须保留（各自带自己的序号），绝不能因合并丢步。 */
    @Test
    public void twoPicksInOneCollectionKeepBothActions() {
        CodegenEntry first = autoItem("Yes", 1, "#q1 > li");
        CodegenEntry second = autoItem("Yes", 3, "#q1 > li");

        CodegenFieldPlanner.Plan plan =
                CodegenFieldPlanner.plan(List.of(first, second), new String[]{}, Map.of());

        Assert.assertEquals("R5-21：同一 List 只声明一个字段", 1, plan.fields.size());
        Assert.assertEquals("PageElementList", plan.fields.get(0).fieldType);
        Assert.assertEquals("两次点击仍要逐条保留在 actionFields", 2, plan.actionFields.size());
        Assert.assertEquals("get(1).click()", plan.actionFields.get(0).action);
        Assert.assertEquals("get(3).click()", plan.actionFields.get(1).action);
        Assert.assertEquals("第 2 个成员必须复用组首字段名，不能生成 edit2",
                plan.fields.get(0).fieldName, plan.actionFields.get(0).fieldName);
        Assert.assertEquals("第 3 个成员必须复用组首字段名，不能生成 edit3",
                plan.fields.get(0).fieldName, plan.actionFields.get(1).fieldName);
    }

    /** 自动成组的条目：整组 CSS + 拾取项序号。 */
    private static CodegenEntry autoItem(String name, int index, String groupCss) {
        return new CodegenEntry("option|" + name + "#" + index, "option", name, LocatorStrategy.CSS,
                500, groupCss, groupCss, null, index, List.of(), List.of(), 5, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE, true);
    }

    /** R5-06：手动成组用 DOM index，乱序勾选时 get(n) 仍指向实际那一项。 */
    @Test
    public void manuallyGroupedPicksUseDomIndexRegardlessOfOrder() {
        List<CodegenEntry> members = List.of(
                member(1), member(0));   // 先勾第 2 项，再勾第 1 项

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(members, new String[]{}, Map.of());

        CodegenFieldSpec f = plan.fields.get(0);
        Assert.assertTrue(f.isList);
        Assert.assertEquals("必须使用 DOM 兄弟序号，而不是勾选顺序", 1, f.listIndex);
        Assert.assertEquals("get(1).click()", f.action);
        Assert.assertTrue("提示里的序号必须与实际 get(n) 一致",
                f.comment != null && f.comment.contains("get(1) only"));
        Assert.assertEquals("手动组的第 2 个成员必须复用组首字段名",
                plan.fields.get(0).fieldName, plan.actionFields.get(0).fieldName);
        Assert.assertEquals("手动组的第 1 个成员必须复用组首字段名",
                plan.fields.get(0).fieldName, plan.actionFields.get(1).fieldName);
    }

    /**
     * get(n) 取的是「定位器第 n 个匹配」，不是 DOM 兄弟序号。同名按钮夹在其它兄弟之间时
     * （本例两个成员是第 6、第 9 个兄弟，而 @RoleElement 只命中 2 个），旧实现会生成
     * get(5)/get(8)，回放直接越界。必须按组内次序压缩成 get(0)/get(1)。
     */
    @Test
    public void groupedPicksUseCompactOrdinalSoGetIndexNeverExceedsMatchCount() {
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(member(5), member(8)), new String[]{}, Map.of());

        Assert.assertEquals("同定位器的两个成员 ⇒ 一个 List 字段", 1, plan.fields.size());
        Assert.assertEquals("PageElementList", plan.fields.get(0).fieldType);
        Assert.assertEquals("get(0).click()", plan.fields.get(0).action);
        Assert.assertEquals("get(0).click()", plan.actionFields.get(0).action);
        Assert.assertEquals("get(1).click()", plan.actionFields.get(1).action);
    }

    /**
     * role 不可定位的"伪组"：两条记录仅因 nth 被 contextKey 抹平而并到一起，实际各自产出唯一 CSS
     * （字段只声明首条、只命中 1 个元素）。此时判 List 会让第二条动作生成 get(1)，回放越界；
     * 必须退回两个独立 PageElement。
     */
    @Test
    public void cssFallbackPseudoGroupDoesNotBecomeList() {
        CodegenEntry first = cssSibling(1);
        CodegenEntry second = cssSibling(2);

        CodegenFieldPlanner.Plan plan =
                CodegenFieldPlanner.plan(List.of(first, second), new String[]{}, Map.of());

        Assert.assertEquals("各自唯一定位器 ⇒ 两个字段", 2, plan.fields.size());
        Assert.assertEquals("PageElement", plan.fields.get(0).fieldType);
        Assert.assertEquals("PageElement", plan.fields.get(1).fieldType);
        Assert.assertFalse("不得生成 get(n) 动作: " + plan.fields.get(1).action,
                plan.fields.get(1).action.startsWith("get("));
        Assert.assertTrue("第二条必须用自己的选择器: " + plan.fields.get(1).annotation,
                plan.fields.get(1).annotation.contains("nth-of-type(2)"));
    }

    /** role 不可定位、兄弟序号互异的两条记录（nth 会被 contextKey 抹平 ⇒ 曾误判成一组）。 */
    private static CodegenEntry cssSibling(int index) {
        String css = "div.row:nth-of-type(" + index + ") > span";
        return new CodegenEntry("generic|#" + index, "generic", "", LocatorStrategy.CSS, 510,
                "role=generic", css, null, index, List.of(), List.of(), 1, "span");
    }

    /** 多次拾取合成的组成员（roleHits=1 ⇒ 复核通过，单条 role 定位器只命中自己）。 */
    private static CodegenEntry member(int index) {
        return new CodegenEntry("listitem|Item#" + index, "listitem", "Item", LocatorStrategy.ROLE,
                105, "role=listitem[name=\"Item\"]", "li.item", null, index, List.of(), List.of(),
                1, "li", false, 1);
    }

    /** 单元素（autoList=false、唯一命中）：行为与改造前完全一致。 */
    @Test
    public void singleElementIsUnaffected() {
        CodegenEntry e = new CodegenEntry("button|Save#0", "button", "Save", LocatorStrategy.CSS,
                500, "#save", "#save", null, 0, List.of(), List.of(), 1, "button", false);

        CodegenFieldSpec f = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of()).fields.get(0);

        Assert.assertEquals("PageElement", f.fieldType);
        Assert.assertEquals("", f.listTarget());
        Assert.assertEquals("click()", f.action);
    }

    /**
     * 复核侧口径必须与生成侧一致：只有「真的会产出 PageElementList」的组才按组要求命中数。
     *
     * <p>两条同 base-sig 的条目，若产物定位器互异（{@code li:nth-child(1)} / {@code (2)}），
     * 生成侧会拆成两个单元素字段（各自 1 命中）。复核侧若仍按「一组 2 个」要求 role 命中 2，
     * 就会把本来正确的 role 定位器整体降级成 CSS。
     */
    @Test
    public void groupMemberCountsOnlyCoverGroupsThatBecomeAList() {
        CodegenEntry first = nthOption(1);
        CodegenEntry second = nthOption(2);

        Assert.assertTrue("产物定位器互异 ⇒ 不该算作会成组的成员",
                CodegenFieldPlanner.listGroupMemberCounts(List.of(first, second)).isEmpty());

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(
                List.of(first, second), new String[]{}, Map.of());
        Assert.assertEquals("拆成两个单元素字段", 2, plan.fields.size());
        for (CodegenFieldSpec f : plan.fields) {
            Assert.assertEquals("PageElement", f.fieldType);
        }
    }

    /** 共用同一产物定位器的两条 ⇒ 确实合成一个 PageElementList，成员数为 2。 */
    @Test
    public void sharedLocatorGroupCountsEveryMember() {
        CodegenEntry a = new CodegenEntry("option|City#0", "option", "City", LocatorStrategy.CSS,
                500, GROUP_CSS, GROUP_CSS, null, 0, List.of(), List.of(), 5, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE);
        CodegenEntry b = new CodegenEntry("option|City#1", "option", "City", LocatorStrategy.CSS,
                500, GROUP_CSS, GROUP_CSS, null, 1, List.of(), List.of(), 5, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE);

        Map<String, Integer> counts = CodegenFieldPlanner.listGroupMemberCounts(List.of(a, b));

        Assert.assertEquals(1, counts.size());
        Assert.assertEquals(2, counts.values().iterator().next().intValue());
        Assert.assertEquals(1, CodegenFieldPlanner.plan(List.of(a, b), new String[]{}, Map.of())
                .fields.size());
    }

    /**
     * 集合项字段名必须来自选项文案（+ 形态后缀），不能退化成 role 词。
     *
     * <p>现场产物 {@code @Element("ul[aria-labelledby='label_sq1'] [role='option']") public
     * PageElementList option;} —— 密保问题的选项文案本身就是这一项的业务语义，
     * 但它是一整句（6 个词），被「整句 name 不参与命名」的规则挡掉，最后退到角色兜底 {@code option}。
     */
    @Test
    public void listFieldNameComesFromOptionTextNotRoleWord() {
        CodegenEntry e = new CodegenEntry(
                "option|Name a memorable city or country#4", "option",
                "Name a memorable city or country", LocatorStrategy.CSS, 500, GROUP_CSS, GROUP_CSS,
                null, 4, List.of(), List.of(), 10, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE, true);

        CodegenFieldSpec f = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of()).fields.get(0);

        Assert.assertEquals("PageElementList", f.fieldType);
        Assert.assertEquals("nameAMemorableCityOrCountryOption", f.fieldName);
    }

    /** 集合项没有可访问名时，也不允许把角色词当字段名（否则同页多个列表会撞成 option2/option3）。 */
    @Test
    public void collectionRoleWithoutNameNeverBecomesTheFieldName() {
        CodegenEntry e = new CodegenEntry("option|#0", "option", "", LocatorStrategy.CSS, 500,
                GROUP_CSS, GROUP_CSS, null, 0, List.of(), List.of(), 3, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE, true);

        CodegenFieldSpec f = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of()).fields.get(0);

        Assert.assertNotEquals("option", f.fieldName);
        Assert.assertNotEquals("option2", f.fieldName);
    }

    /** 同 role+name、仅 nth 序号不同的两条选项（各自唯一）。 */
    private static CodegenEntry nthOption(int n) {
        String css = "ul[aria-labelledby=\"label_sq1\"] > li:nth-child(" + n + ")";
        return new CodegenEntry("option|City#" + n, "option", "City", LocatorStrategy.CSS,
                500, GROUP_CSS, css, null, n, List.of(), List.of(), 1, "li", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE);
    }

    /**
     * 成组只改「身份」，不得丢拾取事实。
     *
     * <p>{@code withGroupIdentity} 曾被改成 18 参构造却漏了最后一个参数，
     * {@code scopedCssSelector} 静默变 null：成组后条目失去页面侧收敛过的唯一作用域 CSS，
     * 列表字段只能回落更宽的选择器（组内 get(n) 与单元素场景不一致）。
     */
    @Test
    public void groupIdentityKeepsScopedCssAndPickFacts() {
        CodegenEntry e = new CodegenEntry("option|City#2", "option", "City", LocatorStrategy.CSS,
                500, GROUP_CSS, GROUP_CSS, null, 2, List.of("iframe#main"), List.of("host-a"), 10,
                "li", true, 7, true, false, "div.dialog li[role=\"option\"]");

        CodegenEntry g = e.withGroupIdentity("option|City#0", 0);

        Assert.assertEquals("作用域 CSS 必须随身份复制", "div.dialog li[role=\"option\"]",
                g.scopedCssSelector);
        Assert.assertEquals("命中数不得清零", 10, g.matchCount);
        Assert.assertEquals("role 复核值不得清零", 7, g.roleHits);
        Assert.assertEquals("勾选态不得丢失", true, g.checked);
        Assert.assertEquals("标签不得丢失", "li", g.tag);
        Assert.assertEquals("frame 链不得丢失", List.of("iframe#main"), g.framePath);
        Assert.assertEquals("shadow 宿主链不得丢失", List.of("host-a"), g.shadowHosts);
        Assert.assertEquals("组内序号必须是新的", 0, g.index);
        Assert.assertTrue("成组条目必须标记为手动组", g.manualList);
    }
}
