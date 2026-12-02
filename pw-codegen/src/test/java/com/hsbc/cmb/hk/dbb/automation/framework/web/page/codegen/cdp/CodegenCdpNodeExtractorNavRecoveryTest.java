package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFieldPlanner;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFieldSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.nls.NlsReverseLookup;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.LocatorCounter;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 「点击即导航元素」拾取兜底契约。
 *
 * <p>Cancel 这类按钮点击后立即跳页，拾取引擎回查时旧 DOM 已销毁（selector/xpath 全落空），
 * 必须用点击捕获阶段同步采集的 {@code info} 直接构造条目，否则元素丢失、代码不生成。
 */
public class CodegenCdpNodeExtractorNavRecoveryTest {

    /** 用点击前快照能重建完整条目：role/name/nlsKey 都在，策略为 role 且标记待复核。 */
    @Test
    public void recoversNavButtonFromClickInfo() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());

        Map<String, Object> info = cancelInfo();
        CodegenEntry entry = extractor.extractFromClickInfo(info, null, List.of());

        assertNotNull("导航按钮不得丢失", entry);
        assertEquals("button", entry.role);
        assertEquals("Cancel", entry.name);
        assertTrue("CSS 候选链必须基于点击时采集的 data-i18n 锚点",
                entry.cssSelector.contains("reset_password_10"));
        assertEquals("无 nls 文件配置时走纯 ROLE 策略",
                LocatorStrategy.ROLE, entry.strategy);
        assertEquals("导航后无法引擎复核，标记待生成期复核",
                CodegenEntry.ROLE_HITS_UNVERIFIED, entry.roleHits);
    }

    /** P1-03：iframe 内的点击即导航元素必须把帧链带进条目，不能退化成主帧 CSS。 */
    @Test
    public void recoversFramePathFromClickInfo() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());

        CodegenEntry entry = extractor.extractFromClickInfo(cancelInfo(), null, List.of(0, 1));

        assertNotNull(entry);
        assertEquals(List.of("iframe:nth-of-type(1)", "iframe:nth-of-type(2)"), entry.framePath);
        assertEquals("跨 frame 时 role 不能跨帧复核，必须走 CSS 穿透链",
                LocatorStrategy.CSS, entry.strategy);
        assertEquals(CodegenEntry.ROLE_HITS_NOT_APPLICABLE, entry.roleHits);
    }

    /** 空 info 不得产出半成品条目。 */
    @Test
    public void nullInfoReturnsNull() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());
        assertEquals(null, extractor.extractFromClickInfo(null, null, List.of()));
        assertEquals(null, extractor.extractFromClickInfo(Map.of(), null, List.of()));
    }

    /**
     * 现场事故（2026-11-27，语言下拉）：{@code <li role="option" id="dropdown-list-_R_kmub7m_-1">}
     * 点击后整页切换语言，恢复路径只剩点击快照。快照里的组提示必须被采信——
     * 产物应是「整组定位器 + get(下标)」，而不是给这一项硬凑 {@code li:has(span[lang="zh-cn"])}。
     *
     * <p>对照组：同一个下拉的触发器 {@code <button id="dropdown-list-_R_kmub7m_">} 与 3 个选项共享 id 前缀
     * （共 4 个元素），所以「按前缀取单项」根本不存在；团队可维护的写法是整组 + 下标。
     */
    @Test
    public void recoversListItemAsAutoListWithPickedIndex() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());

        CodegenEntry entry = extractor.extractFromClickInfo(languageOptionInfo(), null, List.of());

        assertNotNull("集合项不得丢失", entry);
        assertTrue("集合项必须自动成组", entry.autoList);
        assertEquals("整组定位器（下拉容器 + 选项角色）", "[role=\"listbox\"] li[role=\"option\"]",
                entry.cssSelector);
        assertEquals("序号 = 用户实际点的那一项（第 2 个 ⇒ 1）", 1, entry.index);
        assertEquals("命中数 = 组成员数，生成侧据此判 PageElementList", 3, entry.matchCount);
        assertEquals("getByRole 只命中单个选项，与整组语义冲突 ⇒ 必须走 CSS",
                LocatorStrategy.CSS, entry.strategy);
        assertEquals(CodegenEntry.ROLE_HITS_NOT_APPLICABLE, entry.roleHits);
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(entry), new String[]{}, Map.of());
        String comment = plan.fields.get(0).comment;
        assertFalse("组提示已在点击瞬间校验过，不得再打「未校验」REVIEW: " + comment,
                comment != null && comment.contains("NOT verified"));
    }

    /** 端到端：恢复出的集合项经字段规划后，Page 侧是一个 PageElementList，Step 点回 get(1)。 */
    @Test
    public void recoveredListItemGeneratesIndexedAction() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());
        CodegenEntry entry = extractor.extractFromClickInfo(languageOptionInfo(), null, List.of());
        assertNotNull(entry);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(entry), new String[]{}, Map.of());

        CodegenFieldSpec f = plan.fields.get(0);
        assertEquals("PageElementList", f.fieldType);
        assertEquals("get(1).click()", f.action);
        assertTrue("整组定位器必须进产物注解: " + f.annotation, f.annotation.contains("li[role='option']"));
    }

    /** 组提示不可信（序号越界）时不得产出 get(n)：宁可退回单元素，也不能生成会点错项的列表。 */
    @Test
    public void unusableListHintFallsBackToSingleElement() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());

        CodegenEntry entry = extractor.extractFromClickInfo(languageOptionInfo(3, 5), null, List.of());

        assertNotNull(entry);
        assertFalse("序号越界不构成可信的组", entry.autoList);
        assertEquals("退回点击时真正命中的那条选择器", "li[id^=\"dropdown-list-\"]",
                entry.cssSelector);
        assertEquals("未经校验的单元素选择器必须标「不可判定」",
                CodegenEntry.ROLE_HITS_UNDETERMINABLE, entry.matchCount);
    }

    /**
     * 点击快照里的 cssSelector 虽然「当时能解析」，但若是框架生成 id（每次渲染换号），恢复路径必须拒绝：
     * 产物退回 body 占位 + REVIEW，而不是把一条注定失效的选择器写进页面对象。
     */
    @Test
    public void volatileClickSelectorIsRejectedInsteadOfWrittenToPageObject() {
        CodegenCdpNodeExtractor extractor = new CodegenCdpNodeExtractor((m, p) -> null,
                new NlsReverseLookup(new String[0]), counter());
        Map<String, Object> info = Map.of(
                "role", "generic", "name", "", "tag", "input",
                "cssSelector", "#mat-input-3", "nth", 1, "attrs", Map.of());

        CodegenEntry entry = extractor.extractFromClickInfo(info, null, List.of());

        assertNotNull(entry);
        assertEquals("不可复用 ⇒ 占位 html", "html", entry.cssSelector);
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(entry), new String[]{}, Map.of());
        assertEquals("@Element(\"body\")", plan.fields.get(0).annotation);
        assertTrue("必须显式提示无稳定 CSS: " + plan.fields.get(0).comment,
                plan.fields.get(0).comment != null && plan.fields.get(0).comment.contains("no stable CSS"));
    }

    private static Map<String, Object> languageOptionInfo() {
        return languageOptionInfo(3, 1);
    }

    private static Map<String, Object> languageOptionInfo(int count, int index) {
        return Map.of(
                "role", "option",
                "name", "中文(简体)",
                "tag", "li",
                "id", "dropdown-list-_R_kmub7m_-1",
                "cssSelector", "li[id^=\"dropdown-list-\"]",
                "xpath", "/html/body/header/div[3]/ul/li[2]",
                "nth", 1,
                "attrs", Map.of("role", "option"),
                "list", Map.of("selector", "[role=\"listbox\"] li[role=\"option\"]",
                        "count", count, "index", index)
        );
    }

    private static Map<String, Object> cancelInfo() {
        return Map.of(
                "role", "button",
                "name", "Cancel",
                "tag", "button",
                "cssSelector", "button:has(span[data-i18n=\"reset_password_10\"])",
                "xpath", "/html/body/div[3]/form/div[2]/button[1]",
                "nth", 1,
                "className", "btn btn-secondary",
                "attrs", Map.of("data-i18n", "reset_password_10"),
                "childAnchors", List.of("[data-i18n=\"reset_password_10\"]")
        );
    }

    private static LocatorCounter counter() {
        return new LocatorCounter() {
            @Override
            public int count(String cssSelector) {
                return 1;
            }

            @Override
            public int countByRole(String role, String name) {
                return 1;
            }
        };
    }
}
