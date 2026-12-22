package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.config.AutoBrowserProcessor;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.BrowserOverrideManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFieldPlanner;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFieldSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.MultiPageCodegen;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.recorder.CodegenRecorder;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 录制 → 模型 → 产物链路上「动作语义」的回归用例（逐行评审 P0-1 / P0-3）。
 *
 * <p>这些逻辑刻意做成不依赖 Playwright / 面板 / CDP 的纯函数，本机即可逐条验证：
 * 勾选态终态解析、重复动作判定、按本次操作生成动作。
 */
public class CodegenLauncherModelTest {

    // ------------------------------------------------------------------
    // P0-1：勾选态终态由「动作语义」推导，不依赖 CDP 抽取与页面默认 toggle 的时序竞态
    // ------------------------------------------------------------------

    @Test
    public void clickOnUncheckedCheckboxResolvesToChecked() {
        CodegenEntry entry = checkbox(false);
        CodegenEntry after = CodegenLauncher.resolveCheckedState(
                entry, Map.of("checked", Boolean.FALSE), "click");
        assertTrue("未勾选 → 点一下 ⇒ 终态已勾选", after.checked);
        assertEquals(entry.sigKey, after.sigKey);
    }

    @Test
    public void clickOnCheckedCheckboxResolvesToUnchecked() {
        CodegenEntry entry = checkbox(true);
        CodegenEntry after = CodegenLauncher.resolveCheckedState(
                entry, Map.of("checked", Boolean.TRUE), "click");
        assertFalse("已勾选 → 点一下 ⇒ 终态已取消", after.checked);
    }

    @Test
    public void clickOnRadioAlwaysResolvesToChecked() {
        CodegenEntry entry = new CodegenEntry("radio|Yes#0", "radio", "Yes", "ROLE", 100,
                "role=radio[name=\"Yes\"]", "#yes", null, 0, List.of(), List.of(), 1, "input", false);
        CodegenEntry after = CodegenLauncher.resolveCheckedState(
                entry, Map.of("checked", Boolean.FALSE), "click");
        assertTrue("radio 点击必然选中，断言不得停留在 is(false)", after.checked);
    }

    @Test
    public void nonClickOrMissingEvidenceKeepsExtractedState() {
        CodegenEntry entry = checkbox(true);
        assertSame("fill 不是 toggle，不得翻转勾选态",
                entry, CodegenLauncher.resolveCheckedState(entry, Map.of("checked", Boolean.FALSE), "fill"));
        assertSame("注入侧无 checked 证据（旧脚本 / 跨源 iframe）时保留抽取快照",
                entry, CodegenLauncher.resolveCheckedState(entry, Map.of(), "click"));
        CodegenEntry button = new CodegenEntry("button|Save#0", "button", "Save", "ROLE", 100,
                "role=button[name=\"Save\"]", "#save", null, 0);
        assertSame("非勾选类元素不参与终态推导",
                button, CodegenLauncher.resolveCheckedState(button, Map.of("checked", Boolean.TRUE), "click"));
    }

    /** N-02：组件库常见的 div[role=checkbox][aria-checked=true]，已选中再点一次必须出 uncheck()。 */
    @Test
    public void ariaCheckboxCheckedBeforeClickResolvesToUncheck() {
        CodegenEntry entry = new CodegenEntry("checkbox|Terms#0", "checkbox", "Terms", "ROLE", 100,
                "role=checkbox[name=\"Terms\"]", "div[role=checkbox]", null, 0,
                List.of(), List.of(), 1, "div", true);

        CodegenEntry after = CodegenLauncher.resolveCheckedState(
                entry, Map.of("checked", Boolean.TRUE), "click");

        assertFalse("aria-checked=true 是点击前状态，点一下应变为未选中", after.checked);
        CodegenFieldSpec spec = new CodegenFieldSpec("terms", "PageElement", "", null,
                "uncheck", "uncheck()", "isChecked()", false, true, after, null);
        assertEquals("uncheck()", CodegenLauncher.actionForPick(spec, pick(after, "click")));
    }

    // ------------------------------------------------------------------
    // T16：连续 fill 的切分与「按本次值生成动作」
    // ------------------------------------------------------------------

    @Test
    public void incrementalTypingMergesButNewValueSplits() {
        assertTrue("打字追加应合并", CodegenLauncher.isIncremental("A", "AB"));
        assertTrue("退格应合并", CodegenLauncher.isIncremental("ABC", "AB"));
        assertTrue("失焦 change 重报同值应合并（不得产生重复动作）",
                CodegenLauncher.isIncremental("AB", "AB"));
        assertFalse("先填 A 再填 B 必须切分", CodegenLauncher.isIncremental("A", "B"));
        assertFalse(CodegenLauncher.isIncremental(null, "A"));
    }

    /** P1-01：点一下输入框（无值的 click）不得套用字段模板的 fill("末值")，应产出 click()。 */
    @Test
    public void clickOnTextboxDoesNotGenerateFillWithLastValue() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"B\")", "isVisible()", false, true, user, "B");

        assertEquals("聚焦输入框应产出 click()，不能写成 fill(\"末值\")",
                "click()", CodegenLauncher.actionForPick(spec, pick(user, "click")));
    }

    /** P1-01：fill 事件但无 actionValue 时产出空串占位，绝不写死历史值。 */
    @Test
    public void fillWithoutValueUsesEmptyPlaceholder() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"历史值\")", "isVisible()", false, true, user, "历史值");

        assertEquals("无录制值的 fill 只能是空串占位 + TODO，不得回填历史值",
                "fill(\"\")", CodegenLauncher.actionForPick(spec, pick(user, "fill")));
    }

    /** C01：hover 菜单——mouseover 换元素录制的动作生成 hover()。 */
    @Test
    public void hoverActionGeneratesHover() {
        CodegenEntry menu = new CodegenEntry("button|Menu#0", "button", "Menu", "ROLE", 100,
                "role=button[name=\"Menu\"]", "#menu", null, 0, List.of(), List.of(), 1, "button", false);
        CodegenFieldSpec spec = new CodegenFieldSpec("menuBtn", "PageElement", "", null,
                "click", "click()", "isVisible()", false, true, menu, null);
        assertEquals("hover()", CodegenLauncher.actionForPick(spec, pick(menu, "hoverAction")));
    }

    /**
     * C01 生成期去重：hover 后点【同一元素】⇒ 只留 click()（click 隐含 hover，避免冗余行）；
     * hover 后点【不同元素】⇒ 两条都保留（菜单项与触发按钮是不同元素）。
     */
    @Test
    public void hoverFollowedByClickOnSameElementIsDeduplicated() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry menu = new CodegenEntry("button|Menu#0", "button", "Menu", "ROLE", 100,
                "role=button[name=\"Menu\"]", "#menu", null, 0, List.of(), List.of(), 1, "button", false);
        CodegenEntry item = new CodegenEntry("button|Item#0", "button", "Item", "ROLE", 100,
                "role=button[name=\"Item\"]", "#item", null, 1, List.of(), List.of(), 1, "button", false);
        // hover Menu → click Menu（同元素，应去重为一条 click）
        MultiPageCodegen.MultiPageResult same = CodegenLauncher.assembleMultiPage(
                List.of(
                        new CodegenLauncher.Pick(1L, 1L, 1, menu, null, url, null, false, false, "hoverAction"),
                        new CodegenLauncher.Pick(2L, 2L, 1, menu, null, url, null, false, true, "click")),
                new CodegenRecorder(), List.of(), null);
        assertEquals("同元素 hover+click 只留一条 click:\n" + same.stepCode, 1,
                countOccurrences(same.stepCode, "menuBtn.click()"));
        assertEquals("hover() 应被去重:\n" + same.stepCode, 0, countOccurrences(same.stepCode, "menuBtn.hover()"));

        // hover Menu → click Item（不同元素，两条都在）
        MultiPageCodegen.MultiPageResult diff = CodegenLauncher.assembleMultiPage(
                List.of(
                        new CodegenLauncher.Pick(1L, 1L, 1, menu, null, url, null, false, false, "hoverAction"),
                        new CodegenLauncher.Pick(2L, 2L, 1, item, null, url, null, false, false, "click")),
                new CodegenRecorder(), List.of(), null);
        assertTrue("不同元素 hover 应保留:\n" + diff.stepCode, diff.stepCode.contains("menuBtn.hover()"));
        assertTrue("不同元素 click 应保留:\n" + diff.stepCode, diff.stepCode.contains("itemBtn.click()"));
    }

    /** click 覆盖 hover 后必须清掉 hover 游标，下一次语义不同的点击不得覆盖已有动作。 */
    @Test
    public void secondClickAfterHoverCoveredClickIsNotSwallowed() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry checked = new CodegenEntry("checkbox|Remember#0", "checkbox", "Remember", "ROLE", 100,
                "role=checkbox[name=\"Remember\"]", "#rm", null, 0, List.of(), List.of(),
                1, "input", true);
        CodegenEntry unchecked = new CodegenEntry("checkbox|Remember#0", "checkbox", "Remember", "ROLE", 100,
                "role=checkbox[name=\"Remember\"]", "#rm", null, 0, List.of(), List.of(),
                1, "input", false);

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                List.of(
                        new CodegenLauncher.Pick(1L, 1L, 1, checked, null, url, null, false, false, "hoverAction"),
                        new CodegenLauncher.Pick(2L, 2L, 1, checked, null, url, null, false, true, "click"),
                        new CodegenLauncher.Pick(3L, 3L, 1, unchecked, null, url, null, false, true, "click")),
                new CodegenRecorder(), List.of(), null);

        assertTrue("首次点击 check() 必须保留:\n" + result.stepCode,
                result.stepCode.contains(".check();"));
        assertTrue("第二次点击 uncheck() 必须保留:\n" + result.stepCode,
                result.stepCode.contains(".uncheck();"));
        assertEquals("hover 已被首次 click 覆盖:\n" + result.stepCode, 0,
                countOccurrences(result.stepCode, ".hover();"));
    }

    private static int countOccurrences(String s, String sub) {
        if (s == null || sub == null || sub.isEmpty()) return 0;
        int count = 0, idx = 0;
        while ((idx = s.indexOf(sub, idx)) >= 0) { count++; idx += sub.length(); }
        return count;
    }

    /** P1-16：方向键 / 数字键 / 功能键 / 斜杠都是 Playwright 合法键名，白名单不得丢弃。 */
    @Test
    public void pressAcceptsArrowsDigitsFunctionKeysAndSlash() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"\")", "isVisible()", false, true, user, "");

        assertEquals("press(PressKey.ARROW_DOWN)", CodegenLauncher.actionForPick(spec, pick(user, "press:ArrowDown")));
        assertEquals("press(PressKey.DIGIT_1)", CodegenLauncher.actionForPick(spec, pick(user, "press:1")));
        assertEquals("press(PressKey.F5)", CodegenLauncher.actionForPick(spec, pick(user, "press:F5")));
        assertEquals("press(PressKey.SLASH)", CodegenLauncher.actionForPick(spec, pick(user, "press:/")));
        assertEquals("press(PressKey.CONTROL, PressKey.ARROW_UP)",
                CodegenLauncher.actionForPick(spec, pick(user, "press:Control+ArrowUp")));
        // 大小写不一致也归一到枚举，杜绝 "enter"/"Enter" 回放报错
        assertEquals("press(PressKey.ENTER)", CodegenLauncher.actionForPick(spec, pick(user, "press:enter")));
    }

    @Test
    public void fillActionUsesThisPickValueNotFieldTemplate() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"B\")", "isVisible()", false, true, user, "B");

        CodegenLauncher.Pick p = pick(user, "fill");
        p.actionValue = "A";

        assertEquals("第一次填写必须用自己的值", "fill(\"A\")", CodegenLauncher.actionForPick(spec, p));
    }

    @Test
    public void fillActionEscapesValue() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"\")", "isVisible()", false, true, user, "");

        CodegenLauncher.Pick p = pick(user, "fill");
        p.actionValue = "a\"b\\c";

        assertEquals("fill(\"a\\\"b\\\\c\")", CodegenLauncher.actionForPick(spec, p));
    }

    @Test
    public void selectActionUsesThisPickValue() {
        CodegenEntry prov = new CodegenEntry("combobox|Province#0", "combobox", "Province", "ROLE", 100,
                "role=combobox[name=\"Province\"]", "#prov", null, 0, List.of(), List.of(), 1, "select");
        CodegenFieldSpec spec = new CodegenFieldSpec("province", "PageElement", "", null,
                "select", "selectByValue(\"\")", "isVisible()", false, true, prov, "");

        CodegenLauncher.Pick p = pick(prov, "fill");
        p.actionValue = "HK";

        assertEquals("selectByValue(\"HK\")", CodegenLauncher.actionForPick(spec, p));
    }

    /** P1-13：多选 select 的全部选中值要一次性回放，不能只留首项 + TODO。 */
    @Test
    public void multiSelectGeneratesSelectByValuesWithAllValues() {
        CodegenEntry multi = new CodegenEntry("combobox|Colors#0", "combobox", "Colors", "ROLE", 100,
                "role=combobox[name=\"Colors\"]", "#colors", null, 0,
                List.of(), List.of(), 1, "select");
        CodegenFieldSpec spec = new CodegenFieldSpec("colors", "PageElement", "", null,
                "select", "selectByValue(\"\")", "isVisible()", false, true, multi, "");
        CodegenLauncher.Pick p = pick(multi, "fill");
        p.actionValue = "red";
        p.selectedValues = List.of("red", "green", "blue");
        p.valueCount = 3;

        assertEquals("selectByValues(\"red\", \"green\", \"blue\")",
                CodegenLauncher.actionForPick(spec, p));
    }

    /** P1-13：载荷缺 values（老脚本）时仍回退单值路径，不猜值。 */
    @Test
    public void multiSelectWithoutValuesFallsBackToSingle() {
        CodegenEntry multi = new CodegenEntry("combobox|Colors#0", "combobox", "Colors", "ROLE", 100,
                "role=combobox[name=\"Colors\"]", "#colors", null, 0,
                List.of(), List.of(), 1, "select");
        CodegenFieldSpec spec = new CodegenFieldSpec("colors", "PageElement", "", null,
                "select", "selectByValue(\"\")", "isVisible()", false, true, multi, "");
        CodegenLauncher.Pick p = pick(multi, "fill");
        p.actionValue = "red";
        p.valueCount = 3;

        assertEquals("selectByValue(\"red\")", CodegenLauncher.actionForPick(spec, p));
    }

    /** P1-13：stringListOf 对非法载荷（非数组 / 含非字符串）返回 null，不猜值。 */
    @Test
    public void stringListOfRejectsInvalidPayloads() {
        assertEquals(List.of("A", "B"), CodegenLauncher.stringListOf(List.of("A", "B")));
        assertEquals(null, CodegenLauncher.stringListOf("A"));
        assertEquals(null, CodegenLauncher.stringListOf(List.of("A", 2)));
        assertEquals(null, CodegenLauncher.stringListOf(List.of()));
    }

    // ------------------------------------------------------------------
    // T17：导出目录唯一性（同毫秒不得互相覆盖）
    // ------------------------------------------------------------------

    @Test
    public void exportDirAllocatesUniqueFolderOnCollision() throws Exception {
        Path root = Files.createTempDirectory("codegen-export-root-");
        try {
            LocalDateTime t = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 678_000_000);
            String stamp = "20260102-030405-678";

            Files.createDirectories(root.resolve(stamp));
            Path second = CodegenLauncher.allocateExportDir(root, t);
            assertEquals("同毫秒已被占用时必须加序号", stamp + "-2", second.getFileName().toString());

            Files.createDirectories(second);
            Path third = CodegenLauncher.allocateExportDir(root, t);
            assertEquals(stamp + "-3", third.getFileName().toString());
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // T15：会话级 dialog 策略（不再恒 accept）
    // ------------------------------------------------------------------

    @Test
    public void dialogPolicyControlsAccept() {
        assertTrue(CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.ACCEPT, "confirm"));
        assertFalse("dismiss 策略必须真的取消，才能录到取消分支",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.DISMISS, "confirm"));
        assertFalse(CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.DISMISS, "alert"));
        assertTrue("beforeunload 必须放行导航，否则页面停住",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.DISMISS, "beforeunload"));
    }

    @Test
    public void dialogPolicyParsingDefaultsToAccept() {
        assertEquals(CodegenLauncher.DialogPolicy.DISMISS,
                CodegenLauncher.parseDialogPolicy(" DISMISS "));
        assertEquals(CodegenLauncher.DialogPolicy.ACCEPT, CodegenLauncher.parseDialogPolicy(null));
        assertEquals("拼错/未知值回落默认 accept", CodegenLauncher.DialogPolicy.ACCEPT,
                CodegenLauncher.parseDialogPolicy("nope"));
    }

    /** P2-04：同一用例可按类型分别录 confirm 取消 / alert 确认。 */
    @Test
    public void dialogPolicySupportsPerTypeOverrides() {
        Map<String, CodegenLauncher.DialogPolicy> overrides = Map.of(
                "confirm", CodegenLauncher.DialogPolicy.DISMISS,
                "alert", CodegenLauncher.DialogPolicy.ACCEPT);

        assertFalse("confirm 覆盖为取消",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.ACCEPT, overrides, "confirm"));
        assertTrue("alert 覆盖为确认",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.DISMISS, overrides, "alert"));
        assertTrue("prompt 无覆盖，沿用会话默认",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.ACCEPT, overrides, "prompt"));
        assertTrue("beforeunload 恒 accept",
                CodegenLauncher.acceptForDialog(CodegenLauncher.DialogPolicy.DISMISS, overrides, "beforeunload"));
    }

    @Test
    public void dialogPolicyParsesPerTypeOverrides() {
        Map<String, CodegenLauncher.DialogPolicy> parsed = CodegenLauncher.parseDialogPolicies(
                "ALERT=accept, confirm=dismiss, prompt=nope, junk, beforeunload=dismiss");

        assertEquals(3, parsed.size());
        assertEquals(CodegenLauncher.DialogPolicy.ACCEPT, parsed.get("alert"));
        assertEquals(CodegenLauncher.DialogPolicy.DISMISS, parsed.get("confirm"));
        assertEquals(CodegenLauncher.DialogPolicy.ACCEPT, parsed.get("prompt"));
        assertFalse("beforeunload 不接受覆盖", parsed.containsKey("beforeunload"));
    }

    // ------------------------------------------------------------------
    // P0-3：去重键升级为「元素 + 动作签名」
    // ------------------------------------------------------------------

    @Test
    public void identicalPureClickIsDeduplicated() {
        assertTrue(CodegenLauncher.isRepeatedClick("click|click()", "click|click()", "click"));
    }

    @Test
    public void alternatingCheckAndUncheckAreBothKept() {
        assertFalse("勾 → 取消是两次不同动作，不得被吞",
                CodegenLauncher.isRepeatedClick("check|check()", "uncheck|uncheck()", "uncheck"));
    }

    @Test
    public void repeatedNonClickActionIsKept() {
        assertFalse("两次 fill（含不同值提交）不得按连点规则丢弃",
                CodegenLauncher.isRepeatedClick("fill|fill(\"A\")", "fill|fill(\"A\")", "fill"));
        assertFalse(CodegenLauncher.isRepeatedClick(null, "click|click()", "click"));
    }

    @Test
    public void checkboxActionFollowsEachPickState() {
        CodegenFieldSpec spec = spec(checkbox(true), "check()", false);
        CodegenLauncher.Pick first = pick(checkbox(true), "click");
        CodegenLauncher.Pick second = pick(checkbox(false), "click");

        assertEquals("check()", CodegenLauncher.actionForPick(spec, first));
        assertEquals("uncheck()", CodegenLauncher.actionForPick(spec, second));
    }

    @Test
    public void listActionKeepsGetZeroPrefix() {
        CodegenFieldSpec spec = spec(checkbox(false), "uncheck()", true);
        assertEquals("get(0).check()", CodegenLauncher.actionForPick(spec, pick(checkbox(true), "click")));
    }

    /** T14：修饰键必须保留（Ctrl+Enter 不能被压成普通回车），且仍禁止拼入引号/分号。 */
    @Test
    public void modifierKeysArePreserved() {
        CodegenEntry user = new CodegenEntry("textbox|Username#0", "textbox", "Username", "ROLE", 100,
                "role=textbox[name=\"Username\"]", "#u", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("username", "PageElement", "", null,
                "fill", "fill(\"\")", "isVisible()", false, true, user, "");

        assertEquals("press(PressKey.CONTROL, PressKey.ENTER)",
                CodegenLauncher.actionForPick(spec, pick(user, "press:Control+Enter")));
        assertEquals("press(PressKey.SHIFT, PressKey.TAB)",
                CodegenLauncher.actionForPick(spec, pick(user, "press:Shift+Tab")));
        assertEquals("非法按键名仍不得拼进源码", "fill(\"\")",
                CodegenLauncher.actionForPick(spec, pick(user, "press:Enter\";boom")));
    }

    /** T14：file 选择框不得生成 fill(fakepath)，而是可编译的 uploadFile 占位（由人工补资源路径）。 */
    @Test
    public void fileSelectionGeneratesUploadPlaceholder() {
        CodegenEntry file = new CodegenEntry("button|Choose file#0", "button", "Choose file", "ROLE", 100,
                "role=button[name=\"Choose file\"]", "#file", null, 0, List.of(), List.of(), 1, "input");
        CodegenFieldSpec spec = new CodegenFieldSpec("chooseFile", "PageElement", "", null,
                "click", "click()", "isVisible()", false, true, file, null);

        assertEquals("uploadFile(\"TODO_REPLACE_WITH_RESOURCE_NAME\")",
                CodegenLauncher.actionForPick(spec, pick(file, "file")));
    }

    @Test
    public void keyboardEventGeneratesPressAction() {
        CodegenFieldSpec spec = spec(checkbox(true), "check()", false);
        assertEquals("press(PressKey.ENTER)",
                CodegenLauncher.actionForPick(spec, pick(checkbox(true), "press:Enter")));
        assertEquals("press(PressKey.ESCAPE)",
                CodegenLauncher.actionForPick(spec, pick(checkbox(true), "press:Escape")));
        assertEquals("非法按键名不得拼进 Java 源码", "check()",
                CodegenLauncher.actionForPick(spec, pick(checkbox(true), "press:Enter\"); dropTable()")));
    }

    @Test
    public void nonCheckboxUsesFieldPlanAction() {
        CodegenEntry button = new CodegenEntry("button|Save#0", "button", "Save", "ROLE", 100,
                "role=button[name=\"Save\"]", "#save", null, 0);
        CodegenFieldSpec spec = new CodegenFieldSpec("save", "PageElement", "", null,
                "click", "click()", "isVisible()", false, true, button, null);
        assertEquals("click()", CodegenLauncher.actionForPick(spec, pick(button, "click")));
    }

    // ------------------------------------------------------------------

    /** 右键 / 双击必须由「本次录制动作」决定，而不是字段模板里的 click。 */
    @Test
    public void rightClickAndDoubleClickComeFromRecordedAction() {
        CodegenEntry button = new CodegenEntry("button|More#0", "button", "More", "ROLE", 100,
                "role=button[name=\"More\"]", "#more", null, 0, List.of(), List.of(), 1, "button", false);
        CodegenFieldSpec spec = new CodegenFieldSpec("moreBtn", "PageElement", "", null,
                "click", "click()", "isVisible()", false, true, button, null);
        assertEquals("rightClick()", CodegenLauncher.actionForPick(spec, pick(button, "contextmenu")));
        assertEquals("doubleClick()", CodegenLauncher.actionForPick(spec, pick(button, "dblclick")));
        assertEquals("click()", CodegenLauncher.actionForPick(spec, pick(button, "click")));
    }

    /** 右键两次是两次明确动作，不能被「纯连点去重」吞掉。 */
    @Test
    public void rightClickTwiceIsNotDeduplicated() {
        assertFalse(CodegenLauncher.isRepeatedClick("click|rightClick()", "click|rightClick()",
                "click", "contextmenu"));
        assertTrue(CodegenLauncher.isRepeatedClick("click|click()", "click|click()", "click", "click"));
    }

    /** 双击两次同理：dblclick 不走连点去重（否则第二次双击被静默吞掉）。 */
    @Test
    public void doubleClickTwiceIsNotDeduplicated() {
        assertFalse(CodegenLauncher.isRepeatedClick("click|doubleClick()", "click|doubleClick()",
                "click", "dblclick"));
    }

    /**
     * 双击的第一下 click 必须并入 doubleClick：浏览器双击序列是 click(detail=1) → click(detail=2) → dblclick，
     * 注入侧只跳过 detail&gt;1 的那次，剩下的 [click, dblclick] 不合并就会生成 click(); doubleClick();
     */
    @Test
    public void doubleClickMergesItsLeadingClick() {
        CodegenEntry button = new CodegenEntry("button|Open#0", "button", "Open", "ROLE", 100,
                "role=button[name=\"Open\"]", "#open", null, 0, List.of(), List.of(), 1, "button", false);

        List<CodegenLauncher.Pick> merged = CodegenLauncher.mergeDoubleClicks(List.of(
                pickAt(button, "click", 1L), pickAt(button, "dblclick", 2L)));

        assertEquals("第一下 click 应被 doubleClick 吸收", 1, merged.size());
        assertEquals("dblclick", merged.get(0).actionType);
    }

    /** 合并只针对「同元素」：双击别的元素不能把上一次单击吞掉。 */
    @Test
    public void doubleClickDoesNotSwallowAnotherElementsClick() {
        CodegenEntry open = new CodegenEntry("button|Open#0", "button", "Open", "ROLE", 100,
                "role=button[name=\"Open\"]", "#open", null, 0, List.of(), List.of(), 1, "button", false);
        CodegenEntry close = new CodegenEntry("button|Close#0", "button", "Close", "ROLE", 100,
                "role=button[name=\"Close\"]", "#close", null, 0, List.of(), List.of(), 1, "button", false);

        List<CodegenLauncher.Pick> merged = CodegenLauncher.mergeDoubleClicks(List.of(
                pickAt(open, "click", 1L), pickAt(close, "dblclick", 2L)));

        assertEquals("不同元素的两条动作都要保留", 2, merged.size());
    }

    /** 「标记为一组」仍会走 groupAsList → manualList → planner，最终必须产出 PageElementList。 */
    @Test
    public void markedGroupStillProducesPageElementList() {
        CodegenEntry first = new CodegenEntry("button|Item#0", "button", "Item", "ROLE", 100,
                "role=button[name=\"Item\"]", "li.item", null, 0, List.of(), List.of(), 5, "li", false);
        CodegenEntry second = new CodegenEntry("button|Item#1", "button", "Item", "ROLE", 100,
                "role=button[name=\"Item\"]", "li.item", null, 1, List.of(), List.of(), 5, "li", false);

        List<CodegenEntry> grouped = CodegenLauncher.groupAsList(List.of(first, second));
        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(grouped, new String[]{}, Map.of());

        assertTrue("groupAsList 必须标记 manualList", grouped.stream().allMatch(e -> e.manualList));
        assertEquals("一个手动组只声明一个字段", 1, plan.fields.size());
        assertEquals("PageElementList", plan.fields.get(0).fieldType);
        assertTrue(plan.fields.get(0).isList);
        assertEquals("两次拾取的动作都要保留", 2, plan.actionFields.size());
    }

    private static CodegenEntry checkbox(boolean checked) {
        return new CodegenEntry("checkbox|Remember me#0", "checkbox", "Remember me", "ROLE", 100,
                "role=checkbox[name=\"Remember me\"]", "#rm", null, 0,
                List.of(), List.of(), 1, "input", checked);
    }

    private static CodegenFieldSpec spec(CodegenEntry entry, String action, boolean isList) {
        return new CodegenFieldSpec("rememberMe", "PageElement", "", null,
                "check", action, "isChecked()", isList, true, entry, null);
    }

    private static CodegenLauncher.Pick pick(CodegenEntry entry, String actionType) {
        return new CodegenLauncher.Pick(1L, 1L, 1, entry, null, "https://example.test/",
                null, false, true, actionType);
    }

    private static CodegenLauncher.Pick pickAt(CodegenEntry entry, String actionType, long seq) {
        return new CodegenLauncher.Pick(seq, seq, 1, entry, null, "https://example.test/",
                null, false, true, actionType);
    }

    // ------------------------------------------------------------------
    // T08 夹具① / P0-2：两会话「勾选 → 取消」，断言期望值必须按会话取，不得被全局末态覆盖
    // ------------------------------------------------------------------

    /**
     * 会话1 勾选「记住我」→ 会话2 取消。断言类必须产出 {@code assert1=is(true)}、{@code assert2=is(false)}。
     *
     * <p>历史实现把字段视图 checked 取成全局末态（false），两个会话的断言都会被覆盖成 is(false)，回放必红。
     * 这里直接驱动 {@link CodegenLauncher#assembleMultiPage}（package-private），覆盖
     * Pick → buildSession → Assert 源码的完整链路，而不是只测某个纯函数片段。
     */
    @Test
    public void twoSessionsCheckThenUncheck_assertPerSessionState() {
        String url = "https://example.test/portalserver/login";
        // 会话1：勾选（checked=true）；会话2：同一元素取消（checked=false），相同 sigKey
        CodegenEntry checkedInS1 = new CodegenEntry("checkbox|Remember me#0", "checkbox", "Remember me", "ROLE",
                100, "role=checkbox[name=\"Remember me\"]", "#rm", null, 0,
                List.of(), List.of(), 1, "input", true);
        CodegenEntry uncheckedInS2 = new CodegenEntry("checkbox|Remember me#0", "checkbox", "Remember me", "ROLE",
                100, "role=checkbox[name=\"Remember me\"]", "#rm", null, 0,
                List.of(), List.of(), 1, "input", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, checkedInS1, null, url, null, false, false, "click"),
                new CodegenLauncher.Pick(2L, 2L, 2, uncheckedInS2, null, url, null, false, true, "click"));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), null);
        String code = result.assertCode;

        assertTrue("应生成 assert1 方法:\n" + code, code.contains("public void assert1() {"));
        assertTrue("应生成 assert2 方法:\n" + code, code.contains("public void assert2() {"));
        int a1 = code.indexOf("public void assert1() {");
        int a2 = code.indexOf("public void assert2() {");
        assertTrue("assert1 必须在 assert2 之前:\n" + code, a1 >= 0 && a2 > a1);
        String assert1Body = code.substring(a1, a2);
        String assert2Body = code.substring(a2);
        assertTrue("会话1 勾选 ⇒ assert1 期望 is(true):\n" + assert1Body,
                assert1Body.contains("isChecked(), is(true)"));
        assertTrue("会话2 取消 ⇒ assert2 期望 is(false):\n" + assert2Body,
                assert2Body.contains("isChecked(), is(false)"));
    }

    // ------------------------------------------------------------------
    // C02 文件下载：download 事件绑定到触发元素，生成 waitForDownload(() -> trigger)
    // ------------------------------------------------------------------

    @Test
    public void downloadBindsToTriggerAndEmitsWaitForDownload() {
        String url = "https://example.test/portalserver/report";
        CodegenEntry btn = new CodegenEntry("button|Download#0", "button", "Download", "ROLE", 100,
                "role=button[name=\"Download\"]", "#dl", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, btn, null, url, null, false, false, "click"));
        List<CodegenLauncher.DownloadOp> downloads = List.of(
                new CodegenLauncher.DownloadOp(null, "report.pdf", 2L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), downloads, null);
        String step = result.stepCode;

        assertTrue("应生成 waitForDownload 包裹触发点击:\n" + step,
                step.contains("waitForDownload(() -> reportPage.downloadBtn.click())"));
        assertTrue("应带建议文件名:\n" + step, step.contains("downloaded: report.pdf"));
        assertTrue("应 import Download:\n" + step,
                step.contains("import com.microsoft.playwright.Download;"));
        assertFalse("不应残留裸 click（已被 waitForDownload 包裹）:\n" + step,
                step.contains("        reportPage.downloadBtn.click();"));
    }

    /** 事件序号贯通后：download 与触发 Pick 共用同一 seq 时仍必须绑定到 trigger。 */
    @Test
    public void downloadWithSameEventSeqBindsToTrigger() {
        String url = "https://example.test/portalserver/report";
        CodegenEntry btn = new CodegenEntry("button|Download#0", "button", "Download", "ROLE", 100,
                "role=button[name=\"Download\"]", "#dl", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 7L, 1, btn, null, url, null, false, false, "click"));
        List<CodegenLauncher.DownloadOp> downloads = List.of(
                new CodegenLauncher.DownloadOp(null, "report.pdf", 7L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), downloads, null);
        String step = result.stepCode;

        assertTrue("同 seq 的 download 必须包住触发点击:\n" + step,
                step.contains("waitForDownload(() -> reportPage.downloadBtn.click())"));
        assertFalse("不应退化成独立 waitForDownload:\n" + step,
                step.contains("        reportPage.downloadBtn.click();"));
    }

    // ------------------------------------------------------------------
    // C03/C04/C05 页面级动作：scroll / reload / drag
    // ------------------------------------------------------------------

    @Test
    public void scrollActionIsIgnored() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry btn = new CodegenEntry("button|Go#0", "button", "Go", "ROLE", 100,
                "role=button[name=\"Go\"]", "#go", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, btn, null, url, null, false, false, "click"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dx", 0);
        data.put("dy", 640);
        List<CodegenLauncher.PageActionOp> actions = List.of(
                new CodegenLauncher.PageActionOp(null, "scroll", data, 2L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), List.of(), actions, null);
        assertFalse("不得再生成 scrollBy:\n" + result.stepCode, result.stepCode.contains("scrollBy("));
        assertFalse("滚动等待提示也不再输出:\n" + result.stepCode,
                result.stepCode.contains("wait for lazy-loaded content to settle"));
    }

    @Test
    public void reloadActionEmitsRefresh() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry btn = new CodegenEntry("button|Go#0", "button", "Go", "ROLE", 100,
                "role=button[name=\"Go\"]", "#go", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, btn, null, url, null, false, false, "click"));
        List<CodegenLauncher.PageActionOp> actions = List.of(
                new CodegenLauncher.PageActionOp(null, "reload", Map.of(), 2L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), List.of(), actions, null);
        assertTrue("应生成 refresh():\n" + result.stepCode, result.stepCode.contains("homePage.refresh();"));
    }

    /** C03 降级：drag 端点未进字段表时输出 TODO 注释（带选择器摘要），不生成非法源码。 */
    @Test
    public void dragActionEmitsTodoWithSelectors() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry btn = new CodegenEntry("button|Go#0", "button", "Go", "ROLE", 100,
                "role=button[name=\"Go\"]", "#go", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, btn, null, url, null, false, false, "click"));
        Map<String, Object> src = Map.of("cssSelector", "#draggable");
        Map<String, Object> dst = Map.of("cssSelector", "#dropzone");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sourceInfo", src);
        data.put("info", dst);
        List<CodegenLauncher.PageActionOp> actions = List.of(
                new CodegenLauncher.PageActionOp(null, "drag", data, 2L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), List.of(), actions, null);
        assertTrue("TODO 应带源/目标选择器:\n" + result.stepCode,
                result.stepCode.contains("drag from [#draggable] to [#dropzone]"));
        assertFalse("降级不得生成非法 dragTo 占位:\n" + result.stepCode,
                result.stepCode.contains("dragSource.dragTo"));
    }

    /** R5-08：两个端点都已拾取时必须生成真正的 dragTo，而不是永远降级成 TODO。 */
    @Test
    public void dragWithPickedEndpointsEmitsDragTo() {
        String url = "https://example.test/portalserver/home";
        CodegenEntry src = new CodegenEntry("button|Drag#0", "button", "Drag", "ROLE", 100,
                "role=button[name=\"Drag\"]", "#draggable", null, 0,
                List.of(), List.of(), 1, "button", false);
        CodegenEntry dst = new CodegenEntry("button|Drop#0", "button", "Drop", "ROLE", 100,
                "role=button[name=\"Drop\"]", "#dropzone", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, src, null, url, null, false, false, "click"),
                new CodegenLauncher.Pick(2L, 2L, 1, dst, null, url, null, false, false, "click"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sourceInfo", Map.of("cssSelector", "#draggable"));
        data.put("info", Map.of("cssSelector", "#dropzone"));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), List.of(), List.of(),
                List.of(new CodegenLauncher.PageActionOp(null, "drag", data, 3L, 1)), null);

        assertTrue("应生成 source.dragTo(target):\n" + result.stepCode,
                result.stepCode.contains(".dragTo(homePage."));
        assertFalse("端点已解析时不得再输出 TODO:\n" + result.stepCode,
                result.stepCode.contains("drag from ["));
    }

    // ------------------------------------------------------------------
    // T08 夹具③ / P1-07/08：press 触发 confirm→alert 链式 dialog，两段都绑定触发
    // ------------------------------------------------------------------

    /**
     * press:Enter 提交触发 confirm，紧随 alert。
     * 历史实现只认 click 触发且第一个 dialog 后清空 lastElement*，两段都退化成独立 acceptAlert()
     * （监听器晚于弹窗，默认 dismiss，回放必错）。修复后两段都应包在 acceptAlert(() -> press(PressKey.ENTER)) 内。
     */
    @Test
    public void pressTriggeredChainedDialogsBothBindTrigger() {
        String url = "https://example.test/portalserver/login";
        CodegenEntry submit = new CodegenEntry("button|Submit#0", "button", "Submit", "ROLE", 100,
                "role=button[name=\"Submit\"]", "#submit", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 1L, 1, submit, null, url, null, false, false, "press:Enter"));
        List<CodegenLauncher.DialogOp> dialogs = List.of(
                new CodegenLauncher.DialogOp(null, "confirm", true, 2L, 1),
                new CodegenLauncher.DialogOp(null, "alert", true, 3L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), dialogs, null);
        String step = result.stepCode;

        int bound = 0;
        int idx = 0;
        while ((idx = step.indexOf("acceptAlert(() ->", idx)) >= 0) {
            bound++;
            idx += 1;
        }
        assertEquals("confirm + alert 两段都应绑定触发:\n" + step, 2, bound);
        assertTrue("触发动作必须是本步 press(PressKey):\n" + step, step.contains("press(PressKey.ENTER)"));
        assertFalse("不应出现未绑定触发的独立 acceptAlert():\n" + step,
                step.matches("(?s).*acceptAlert\\(\\);.*"));
    }

    /** 事件序号贯通后：dialog 与触发 Pick 共用同一 seq 时仍必须绑定到 trigger。 */
    @Test
    public void dialogWithSameEventSeqBindsToTrigger() {
        String url = "https://example.test/portalserver/login";
        CodegenEntry submit = new CodegenEntry("button|Submit#0", "button", "Submit", "ROLE", 100,
                "role=button[name=\"Submit\"]", "#submit", null, 0,
                List.of(), List.of(), 1, "button", false);
        List<CodegenLauncher.Pick> picks = List.of(
                new CodegenLauncher.Pick(1L, 7L, 1, submit, null, url, null, false, false, "click"));
        List<CodegenLauncher.DialogOp> dialogs = List.of(
                new CodegenLauncher.DialogOp(null, "confirm", true, 7L, 1));

        MultiPageCodegen.MultiPageResult result = CodegenLauncher.assembleMultiPage(
                picks, new CodegenRecorder(), dialogs, null);
        String step = result.stepCode;

        assertTrue("同 seq 的 dialog 必须包住触发点击:\n" + step,
                step.contains("acceptAlert(() -> loginPage.submitBtn.click())"));
        assertFalse("不应退化成独立 acceptAlert():\n" + step,
                step.matches("(?s).*acceptAlert\\(\\);.*"));
    }

    /** P2-05：键名本身含 '+' 时，末段才是键、前段才是修饰键。 */
    @Test
    public void pressActionExprKeepsPlusKeyIntact() {
        assertEquals("field.press(PressKey.PLUS)",
                CodegenLauncher.pressActionExpr("field.", "+"));
        assertEquals("field.press(PressKey.SHIFT, PressKey.PLUS)",
                CodegenLauncher.pressActionExpr("field.", "Shift++"));
        assertEquals("field.press(PressKey.CONTROL, PressKey.SHIFT, PressKey.PLUS)",
                CodegenLauncher.pressActionExpr("field.", "Control+Shift++"));
        assertEquals("field.press(PressKey.CONTROL, PressKey.ENTER)",
                CodegenLauncher.pressActionExpr("field.", "Control+Enter"));
    }

    /** 泵间隔由调度器提供；不得在持有 Page 句柄期间跨间隔等待，否则会制造导航竞态。 */
    @Test
    public void eventPumpAvoidsStalePageHandleWindow() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/CodegenLauncher.java"));

        assertFalse("不得让同一 Page 句柄跨越整个间隔",
                src.contains("p.waitForTimeout(pumpIntervalMs)"));
        assertTrue("P95 超阈值加速泵（间隔更短）",
                src.contains("pumpIntervalMs.set(PUMP_INTERVAL_FALLBACK_MS)"));
        assertTrue("自调度泵",
                src.contains("eventPump.schedule(pumpTask[0], sessions.pumpIntervalMs.get()"));
        assertTrue("每拍先取活动页并检查关闭状态", src.contains("p == null || p.isClosed()"));
        assertFalse("状态不再由泵同步", src.contains("__CODEGEN_PUMP_STATE__"));
    }

    /** 导航补注后必须恢复高亮/状态条，且泵要把 UI API 纳入自检。 */
    @Test
    public void navigationReinstrumentRestoresPickStatus() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/CodegenLauncher.java"));
        String injector = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/inject/CodegenScriptInjector.java"));

        assertTrue("泵自检必须覆盖高亮 API",
                src.contains("typeof window.__CODEGEN_SET_HIGHLIGHT__ === 'function'"));
        assertTrue("泵自检必须覆盖状态条 API",
                src.contains("typeof window.__CODEGEN_SET_STATUS__ === 'function'"));
        assertTrue("泵补注后必须重推状态", src.contains("pushPickStatus(page, statusArg)"));
        assertTrue("主页导航回调必须恢复状态",
                src.contains("pushPickStatus(frame, pickStatusArg(sessions.pickOn.get()"));
        assertTrue("导航回调必须在补注后执行", injector.contains("after.accept(frame)"));
    }

    /** 页面加载完成前禁止拾取：面板、页面控制条与 Java 命令门禁必须同源。 */
    @Test
    public void pickingIsGatedUntilPageLoadComplete() throws Exception {
        String launcher = readLauncherSource();
        String panelHtml = Files.readString(Path.of("src/main/resources/codegen/panel.html"));
        String panel = Files.readString(Path.of("src/main/resources/codegen/panel.js"));
        String inject = Files.readString(Path.of("src/main/resources/codegen/codegen-inject.js"));

        assertTrue("面板初始按钮必须禁用且文案为加载中",
                panelHtml.contains("id=\"btn-start\"") && panelHtml.contains("disabled>页面加载中"));
        assertTrue("面板必须识别 page-loading 生命周期", panel.contains("'page-loading': true"));
        assertTrue("加载态必须禁用面板按钮",
                panel.contains("s === 'page-loading'") && panel.contains("btn.disabled = true"));
        assertTrue("页面控制条必须识别 loading", inject.contains("state === 'loading'"));
        assertTrue("页面控制条按钮必须禁用", inject.contains("toggle.disabled = (state === 'loading')"));

        assertTrue("Java 必须等待页面 load 完成", launcher.contains("waitForLoadState(LoadState.LOAD"));
        assertTrue("Java 必须有 readyState 判据", launcher.contains("isPageLoaded(Page page)"));
        assertTrue("start 命令必须拦截未加载页面",
                launcher.contains("if (!isPageLoaded(sessions.active.get()))"));
        assertFalse("无页面句柄不得放行", CodegenLauncher.isPageLoaded(null));

        java.lang.reflect.Method arg = CodegenLauncher.class.getDeclaredMethod(
                "pickStatusArg", boolean.class, boolean.class, boolean.class, boolean.class);
        arg.setAccessible(true);
        Map<?, ?> loading = (Map<?, ?>) arg.invoke(null, true, false, false, false);
        assertEquals("loading", loading.get("status"));
        assertEquals(Boolean.FALSE, loading.get("on"));
        Map<?, ?> ready = (Map<?, ?>) arg.invoke(null, false, false, false, true);
        assertEquals("ready", ready.get("status"));
    }

    /** 同一按钮跨重渲染导致 hash/eid 变化时，必须按稳定定位器复用原字段，不能产出 xxx2。 */
    @Test
    public void duplicatePickUsesStableLocatorInsteadOfRawHash() throws Exception {
        String src = readLauncherSource();
        assertTrue("入库前必须做同元素去重",
                src.contains("findDuplicatePick(entry, docId, eid, pickPageKey, picked, pickIndex)"));

        CodegenEntry first = cssEntry("div[class*='uZDO8'] > button[class*='woE5w']");
        CodegenEntry rerendered = cssEntry("div[class*='aB3dE'] > button[class*='xY9zQ']");
        CodegenLauncher.PageUrl u1 =
                new CodegenLauncher.PageUrl(null, "https://example.test/logon?lang=en&t=1");
        CodegenLauncher.PageUrl u2 =
                new CodegenLauncher.PageUrl(null, "https://example.test/logon?lang=en&t=2");

        assertTrue("hash 变化不应生成第二个字段",
                CodegenLauncher.sameStableElement(first, rerendered, u1, u2));
        assertFalse("nth 序号不同的孪生元素不能合并",
                CodegenLauncher.sameStableElement(cssEntry("button:nth-of-type(2)"),
                        cssEntry("button:nth-of-type(3)"), u1, u2));
    }

    /** 5 个 show/hide password 按钮 CSS 相同但 DOM 身份不同，绝不能被判为同一元素去重。 */
    @Test
    public void differentDomIdentityDefeatsCssDeduplication() {
        assertTrue("不同 eid 的同类按钮必须判为不同元素",
                CodegenLauncher.differentIdentity("doc-1", "btn-new-password",
                        "doc-1", "btn-retype-password", true));
        assertFalse("同 docId/eid 才是同一元素",
                CodegenLauncher.differentIdentity("doc-1", "btn-new-password",
                        "doc-1", "btn-new-password", true));
        assertFalse("对方无身份时不能据 CSS 判不同（保留原逻辑）",
                CodegenLauncher.differentIdentity("doc-1", "btn-new-password",
                        "", "", false));
    }

    /** 首帧拾取往返期间到达的 fill 必须缓冲并在拾取完成后回放。 */
    @Test
    public void pendingActionsAreBufferedUntilPickCompletes() throws Exception {
        String src = readLauncherSource();
        assertTrue("未绑定动作必须缓冲", src.contains("bufferPendingAction(pendingActions, pendingKey, a)"));
        assertTrue("拾取完成后必须回放", src.contains("replayPendingActions.accept(e, info)"));

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("cssSelector", "#newPassword");
        info.put("url", "https://example.test/portalserver/reset-password");
        String key = CodegenLauncher.pendingActionKey(info);
        assertFalse("pending key must not be null", key == null || key.isEmpty());
        info.put("docId", "doc-1");
        info.put("eid", "1");
        Map<String, Object> twin = new LinkedHashMap<>(info);
        twin.put("eid", "2");
        assertFalse("同 CSS 的孪生元素必须使用不同缓冲键",
                CodegenLauncher.pendingActionKey(info).equals(CodegenLauncher.pendingActionKey(twin)));

        java.util.concurrent.ConcurrentMap<String,
                java.util.concurrent.ConcurrentLinkedQueue<Map<String, Object>>> pending =
                new java.util.concurrent.ConcurrentHashMap<>();
        CodegenLauncher.bufferPendingAction(pending, key, Map.of("type", "fill", "value", "a"));
        CodegenLauncher.bufferPendingAction(pending, key, Map.of("type", "fill", "value", "ab"));
        assertEquals(2, pending.get(key).size());
    }

    /** 导航期对象失效必须按对象状态 + PlaywrightException 类型判断，不能靠错误文本匹配。 */
    @Test
    public void transientDriverErrorsUseStateAndTypeChecks() throws Exception {
        String launcher = readLauncherSource();
        String injector = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/inject/CodegenScriptInjector.java"));
        String cdp = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CodegenCdpSession.java"));

        assertTrue("泵须先检查 Page 句柄", launcher.contains("p == null || p.isClosed()"));
        assertTrue("泵须按 PlaywrightException 捕获", launcher.contains("catch (PlaywrightException e)"));
        assertFalse("不得保留错误文本匹配", launcher.contains("isTransientPlaywrightObjectError"));
        assertTrue("补注不得持有导航回调的旧 frame 句柄", injector.contains("page.onFrameNavigated(ignored"));
        assertTrue("补注须重新枚举当前 frame", injector.contains("currentFrames = page.frames()"));
        assertTrue("补注仍须检查当前 frame 是否 detach", injector.contains("frame.isDetached()"));
        assertTrue("补注须按 PlaywrightException 捕获", injector.contains("catch (PlaywrightException e)"));
        assertFalse("不得保留错误文本匹配", injector.contains("isTransientFrameError"));
        assertTrue("CDP 发送前须检查 Page", cdp.contains("page == null || page.isClosed()"));
        assertTrue("CDP 须按 PlaywrightException 捕获", cdp.contains("catch (PlaywrightException e)"));
        assertFalse("不得保留错误文本匹配", cdp.contains("isTransientCdpObjectError"));
    }

    /** 一个 DOM 事件只分配一次序号：pick/dialog/download/reload/drag 都复用 bridge 入口的 EventRef。 */
    @Test
    public void domEventSequenceIsThreadedThroughAllArtifacts() throws Exception {
        String src = readLauncherSource();

        assertTrue("序号必须在 bridge 入口分配一次",
                src.contains("EventRef ref = new EventRef(EVENT_SEQ.incrementAndGet(), currentSession(sessionSeq));"));
        assertTrue("dialog 必须复用事件身份", src.contains("EventRef ref = eventRef(page);"));
        assertTrue("download 必须复用事件身份", src.contains("new DownloadOp(page, name, ref.seq, ref.session)"));
        assertTrue("dialog 不得自行递增序号",
                !src.contains("new DialogOp(page, dialog.type(), accept, EVENT_SEQ.incrementAndGet()"));
        assertTrue("download 不得自行递增序号",
                !src.contains("new DownloadOp(page, name, EVENT_SEQ.incrementAndGet()"));
        assertTrue("首次拾取复用事件身份",
                src.contains("new Pick(PICK_SEQ.incrementAndGet(), eventRef.seq, eventRef.session,"));
        assertTrue("重复动作复用事件身份",
                src.contains("new Pick(PICK_SEQ.incrementAndGet(), ref.seq, ref.session,"));
        assertTrue("同序号时 pick 必须排在 dialog/download 之前",
                src.contains("thenComparingInt(SessionItem::order)"));
        assertTrue("dialog 允许与触发 Pick 同序号", src.contains("item.dialog.seq >= lastElementPick.seq"));
        assertTrue("download 允许与触发 Pick 同序号", src.contains("item.download.seq >= lastElementPick.seq"));
    }

    /** CDP 高频往返优化：广播去重、连续导航合并、未启用 Overlay 时空发命令清零。 */
    @Test
    public void cdpRoundTripsAvoidRedundantWork() throws Exception {
        String src = readLauncherSource();
        assertTrue("活动页已在会话表时不再重复推送",
                src.contains("active != null && !pages.containsKey(active)"));
        assertTrue("重复 Stop 不再广播",
                src.contains("// 状态量没有变化，不重复广播（首轮 Stop 已推过所有页面）"));

        String injector = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/inject/CodegenScriptInjector.java"));
        assertTrue("导航任务按页序号合并", injector.contains("private static final Map<Page, AtomicInteger> NAV_SEQ"));
        assertTrue("过期导航任务直接丢弃", injector.contains("if (navSeq.get() != eventSeq) return;"));

        String cdp = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CodegenCdpSession.java"));
        assertTrue("未启用 Overlay 时跳过 disable 往返", cdp.contains("if (!overlayTouched) return;"));
    }

    /** 拾取主链路的高频查找必须走会话索引，同时保留线性兜底防止 entry 改写后索引陈旧。 */
    @Test
    public void pickLookupsUseSessionIndexWithLinearFallback() throws Exception {
        String src = readLauncherSource();

        assertTrue("必须有拾取索引", src.contains("private static final class PickIndex"));
        assertTrue("落库时同步索引", src.contains("pickIndex.add(pk)")
                && src.contains("pickIndex.add(np)"));
        assertTrue("字段匹配走索引", src.contains("matchFieldKey(info, picked, pickIndex)"));
        assertTrue("重复判定走索引", src.contains("findDuplicatePick(entry, docId, eid, pickPageKey, picked, pickIndex)"));
        assertTrue("孪生消歧走索引",
                src.contains("disambiguateSigKey(entry, docId, eid, picked, pickIndex)"));
        assertTrue("末条 fill 走索引",
                src.contains("lastFillPick(picked, matchedKey, pickSession, pickIndex)"));
        assertTrue("保留线性兜底", src.contains("for (Pick p : picked)"));
    }

    /** 重建字段视图必须保留 docId/eid，否则 NLS 语义缓存会跨文档复用。 */
    @Test
    public void fieldPicksKeepDocumentIdentity() throws Exception {
        String src = readLauncherSource();
        assertTrue("fieldPicks 必须复制页面侧身份", src.contains("copy.identify(p.docId, p.eid);"));
        assertTrue("NLS 缓存键必须包含 docId", src.contains("String cacheKey = p.docId +"));
    }

    /** 所有结束路径都必须走统一终稿入口，且定稿生成不能被 stopped 状态挡掉。 */
    @Test
    public void everyEndPathFinalizesArtifacts() throws Exception {
        String src = readLauncherSource();

        assertTrue("定稿生成不得被 stopped 闸门挡掉",
                src.contains("(!finalizing && stopped.get())"));
        assertTrue("Stop 定稿标记", src.contains("sessions.stopped, /*skipVerify=*/false, /*finalizing=*/true, lastGenerated"));
        assertTrue("close 必须走终稿入口", src.contains("case \"close\":") && src.contains("finalizeSession.run();"));
        assertTrue("关窗必须走终稿入口", src.contains("panel.onClose(() ->")
                && src.contains("// 关窗也是正常结束路径：拆会话前必须定稿"));
        assertTrue("看门狗兜底也必须走终稿入口",
                src.contains("// 兜底路径：onClose 未被派发") && src.contains("finalizeSession.run();"));
        assertTrue("统一终稿入口必须生成并落定产物",
                src.contains("/*finalizing=*/true, lastGenerated"));
    }

    /** 空选择器是不可判定；清缓存必须覆盖已持有的 scopeView。 */
    @Test
    public void cdpCounterUsesUnknownForEmptySelectorAndClearsScopeViews() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CdpLocatorCounter.java"));
        assertTrue("空选择器返回 -1", src.contains("if (cssSelector == null || cssSelector.isEmpty()) return -1;"));
        assertTrue("清缓存必须遍历已创建视图", src.contains("new ArrayList<>(scopeViews.values())"));
        assertTrue("不能递归调用视图 clearCache",
                !src.contains("view.clearCache()"));
    }

    /** 泵周期、延迟采样、语义缓存必须按会话保存，不能跨会话复用。 */
    @Test
    public void sessionMetricsAndSemanticCacheAreNotStatic() throws Exception {
        String src = readLauncherSource();

        assertFalse("泵周期不得 static", src.contains("private static volatile int pumpIntervalMs"));
        assertFalse("语义缓存不得 static",
                src.contains("private static final Map<String, Boolean> TEXT_SEMANTIC_CACHE"));
        assertFalse("点击时间戳不得 static", src.contains("private static final AtomicLong LAST_CLICK_PAGE_MS"));
        assertTrue("语义缓存按会话创建",
                src.contains("final Map<String, Boolean> textSemanticCache = newSemanticCache();"));
        assertTrue("生成/装配必须透传会话缓存",
                src.contains("Map<String, Boolean> semanticCache) {")
                        && src.contains("resolveTextSemanticSigs(fieldPicks, semanticCache)"));
    }

    /** 宽泛 catch 必须区分已知驱动异常，程序异常要带堆栈。 */
    @Test
    public void broadCatchesKeepUnexpectedFailuresVisible() throws Exception {
        String counter = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CdpLocatorCounter.java"));
        assertTrue("已知 Playwright 异常单独降级", counter.contains("catch (PlaywrightException e)"));
        assertTrue("程序异常 WARN 带堆栈", counter.contains("e.toString(), e"));

        String engine = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/engine/CodegenEngine.java"));
        assertTrue("引擎失败带堆栈", engine.contains("t.toString(), t"));
        assertTrue("引擎失败写入 lastError", engine.contains("public String lastError()"));

        String extractor = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CodegenCdpNodeExtractor.java"));
        assertTrue("抽取失败带堆栈", extractor.contains("e.toString(), e"));
    }

    /** 抽取成功/失败都要释放 CDP RemoteObject，长会话不能累积 objectId。 */
    @Test
    public void cdpRemoteObjectsAreReleased() throws Exception {
        String extractor = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CodegenCdpNodeExtractor.java"));
        assertTrue("必须调用 Runtime.releaseObject",
                extractor.contains("sender.send(\"Runtime.releaseObject\", Map.of(\"objectId\", objectId))"));
        assertTrue("抽取结束必须统一释放", extractor.contains("finally {")
                && extractor.contains("releaseRemoteObject(objectId);"));
        assertTrue("iframe owner 解析也必须释放",
                extractor.contains("private String iframeOwnerSelector(long ownerBackendNodeId)"));

        String locator = Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/cdp/CdpFrameLocator.java"));
        assertTrue("定位阶段解析失败的 objectId 也要释放",
                locator.contains("releaseRemoteObject(objectId);"));
    }

    /** 面板 DOM 更新优化：出站队列有界、pickId 幂等、滚动合并、代码区按 label 恢复。 */
    @Test
    public void panelDomUpdatesAreBoundedAndBatched() throws Exception {
        String panel = Files.readString(Path.of(
                "src/main/resources/codegen/panel.js"));
        assertTrue("出站命令队列必须有上限", panel.contains("var OUTBOX_MAX = 256"));
        assertTrue("超限后丢最旧命令", panel.contains("window.__codegenOutbox.shift()"));
        assertTrue("同一 pickId 不建重复行",
                panel.contains("var existing = tbody.querySelector('tr[data-pick-id=\"' + id + '\"]')"));
        assertTrue("步骤滚动按帧合并", panel.contains("function scheduleStepsScroll()"));
        assertEquals("scrollHeight 只允许在合并滚动函数里读取一次", 1,
                countOccurrences(panel, "body.scrollTop = body.scrollHeight;"));
        assertTrue("代码区按页面标签恢复",
                panel.contains("if (blocks[i].label === previousLabel) { current = i; break; }"));
    }

    /** 面板打开路径必须取 PlaywrightConfigManager 的 effective browser，而非原始配置文件值。 */
    @Test
    public void panelOpenUsesEffectiveBrowserTypeRatherThanRawConfig() {
        String rawType = System.getProperty("playwright.browser.type");
        System.setProperty("playwright.browser.type", "chromium");
        try {
            AutoBrowserProcessor.clearProcessingState();
            BrowserOverrideManager.setOverrideBrowser("firefox");

            assertEquals("TestContext 覆盖应压过配置文件 chromium",
                    "firefox", CodegenLauncher.panelBrowserType());
        } finally {
            AutoBrowserProcessor.clearProcessingState();
            if (rawType == null) {
                System.clearProperty("playwright.browser.type");
            } else {
                System.setProperty("playwright.browser.type", rawType);
            }
        }
    }

    private static String readLauncherSource() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/com/hsbc/cmb/hk/dbb/automation/framework/web/page/codegen/CodegenLauncher.java"));
    }

    private static CodegenEntry cssEntry(String css) {
        return new CodegenEntry("button|Change#0", "button", "Change", "CSS", 100, css, css, "", 0);
    }
}
