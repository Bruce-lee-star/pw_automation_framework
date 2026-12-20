package com.hsbc.cmb.hk.dbb.automation.framework.web.utils;

import org.hamcrest.Matcher;
import org.hamcrest.StringDescription;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WEB-P1-5 种子测试：国际化语言状态（无浏览器，纯逻辑）。
 * 覆盖默认无语言、set/get 往返、reset 清状态、可见文本剥 HTML、模板编译占位符替换。
 */
public class NLSUtilsTest {

    @After
    public void tearDown() {
        NLSUtils.reset();
    }

    @Test
    public void setGetReset_roundTrip() {
        NLSUtils.reset();
        assertNull(NLSUtils.getLanguage());
        NLSUtils.setLanguage("zh");
        assertEquals("zh", NLSUtils.getLanguage());
        NLSUtils.reset();
        assertNull("reset 应清空语言状态", NLSUtils.getLanguage());
    }

    @Test
    public void visibleText_stripsHtmlTags() {
        String visible = NLSUtils.visibleText("<b>Hello</b> world");
        assertFalse("visibleText 应剥离 HTML 标签", visible.contains("<"));
        assertTrue(visible.contains("Hello"));
        assertTrue(visible.contains("world"));
    }

    @Test
    public void normalizeText_fullWidthAndHalfWidthConverge() {
        assertEquals("NFKC 全角标点应收敛为半角", "Hello,World!",
                NLSUtils.normalizeText("Hello，World！"));
        assertEquals("CJK 句号/顿号/分号应收敛", "a.b,c;d",
                NLSUtils.normalizeText("a。b、c；d"));
        assertEquals("弯引号应收敛为直引号", "\"abc\" 'def'",
                NLSUtils.normalizeText("“abc” ‘def’"));
        assertTrue("直引号形态归一后应与弯引号相等",
                NLSUtils.isSameText("“abc”", "\"abc\""));
        assertTrue("全角/半角逗号归一后应相等",
                NLSUtils.isSameText("用户名，密码", "用户名,密码"));
        assertFalse("非标点字符差异不得被吞掉",
                NLSUtils.isSameText("用户名", "用户明"));
        assertThat("包含判断也应兼容全/半角标点",
                "请不要使用下列符号：* / ? &", NLSUtils.containsText("下列符号:"));
    }

    @Test
    public void normalizeText_collapsesWhitespaceAndNullSafe() {
        assertEquals("多余空白应收敛为单个空格", "a b", NLSUtils.normalizeText("a  b"));
        assertEquals("null 输入返回空串", "", NLSUtils.normalizeText(null));
        assertFalse("空白差异不应与「无空格」混为一谈",
                NLSUtils.isSameText("a b", "ab"));
    }

    /** 真实 NLS 文案「。 (備註：...)」：句号后空格是原文一部分，归一不得吞掉，全/半角标点须等价。 */
    @Test
    public void normalizeText_keepsSpaceAfterSentenceEnd() {
        String nlsText = "你錯誤輸入短訊驗證碼的次數已達到上限，請返回登入頁面重設密碼及保安問題。 (備註：E001)";
        String halfWidth =
                "你錯誤輸入短訊驗證碼的次數已達到上限,請返回登入頁面重設密碼及保安問題. (備註:E001)";
        assertTrue("归一后句号后的空格必须保留",
                NLSUtils.normalizeText(nlsText).contains(". (備註:E001)"));
        assertEquals("全角/半角标点形态归一后应完全一致",
                NLSUtils.normalizeText(halfWidth), NLSUtils.normalizeText(nlsText));
        assertTrue("半角句号+空格也应兼容", NLSUtils.isSameText(nlsText, halfWidth));
    }

    /** 断言入口：标点全/半角、多余空白、零宽分隔符、标点前空格都应视为同一文本。 */
    @Test
    public void matchesText_ignoresSymbolWidthWhitespaceAndZeroWidthChars() {
        assertThat("全/半角标点", "确认：取消（是）", NLSUtils.matchesText("确认:取消(是)"));
        assertThat("多余空白", "Privacy  and   Security", NLSUtils.matchesText("Privacy and Security"));
        assertThat("标点前空格", "Privacy and Security ,", NLSUtils.matchesText("Privacy and Security,"));
        assertThat("零宽分隔符", "Security\u200BPrivacy", NLSUtils.matchesText("Security Privacy"));
        assertThat("&nbsp; 实体", "保安編碼器 圖示", NLSUtils.matchesText("保安編碼器&nbsp;圖示"));
        assertFalse("内容不同不得判为一致", NLSUtils.matchesText("Privacy and Security").matches("Private"));
    }

    /** 导航路径/面包屑：引号括号风格、路径分隔符与两侧空白都应视为同一文本。 */
    @Test
    public void matchesText_handlesNavigationSymbolStyles() {
        String nls = "「更多」>「設定」>「重設密碼」";
        assertThat("DOM 拼接插入空格", "「更多」 > 「設定」 > 「重設密碼」", NLSUtils.matchesText(nls));
        assertThat("半角引号风格", "\"更多\">\"設定\">\"重設密碼\"", NLSUtils.matchesText(nls));
        assertThat("双角引号 + 单角引号分隔", "『更多』›『設定』›『重設密碼』", NLSUtils.matchesText(nls));
        assertThat("单角引号分隔 + 空格", "「更多」 › 「設定」 › 「重設密碼」", NLSUtils.matchesText(nls));
        assertTrue("全角尖括号", NLSUtils.isSameText(nls, "「更多」＞「設定」＞「重設密碼」"));
        assertTrue("书名号 ↔ 法式引号", NLSUtils.isSameText("《設定》", "«設定»"));
        assertTrue("方括号风格", NLSUtils.isSameText("【提示】", "[提示]"));
        assertTrue("破折号 ↔ 连字符", NLSUtils.isSameText("1–2", "1-2"));
        assertFalse("内容不同不得放行", NLSUtils.matchesText(nls).matches("「更多」>「設定」"));
    }

    /**
     * 路径/层级分隔符的全角形态（{@code ／ ＼ ｜}）：面包屑写 {@code "設定／密碼"}、页面写 {@code "設定/密碼"}
     * 必须视为同一文本；但斜杠与反斜杠语义不同，仍须区分。
     */
    @Test
    public void matchesText_handlesPathSeparatorWidths() {
        assertTrue("全角斜杠 ↔ 半角斜杠", NLSUtils.isSameText("設定／密碼", "設定/密碼"));
        assertTrue("全角反斜杠 ↔ 半角反斜杠", NLSUtils.isSameText("設定＼密碼", "設定\\密碼"));
        assertTrue("全角竖线 ↔ 半角竖线", NLSUtils.isSameText("是｜否", "是|否"));
        assertTrue("分隔符两侧空白不影响判定", NLSUtils.isSameText("設定 / 密碼", "設定/密碼"));
        assertThat("页面用全角斜杠", "設定／密碼", NLSUtils.matchesText("設定/密碼"));
        assertThat("页面用全角反斜杠", "C: ＼ Users", NLSUtils.matchesText("C:\\Users"));
        assertEquals("节点拆分出的反斜杠两侧空白应去掉", "C:\\Users\\Public",
                NLSUtils.normalizeText("C: ＼ Users ＼ Public"));
        assertFalse("分隔符不是可有可无的字符", NLSUtils.isSameText("設定/密碼", "設定密碼"));
        assertFalse("斜杠与反斜杠语义不同，不得互相放行",
                NLSUtils.isSameText("設定/密碼", "設定\\密碼"));
    }

    /** 定位侧（Playwright 只能收正则）：全角分隔符与两侧空白都要能在未归一的页面文本上命中。 */
    @Test
    public void textPattern_matchesFullWidthPathSeparators() {
        Pattern slash = NLSUtils.textPattern("設定/密碼");
        assertTrue("全角斜杠页面写法应命中", slash.matcher("設定／密碼").matches());
        assertTrue("半角斜杠原样命中", slash.matcher("設定/密碼").matches());
        assertTrue("两侧空白应容忍", slash.matcher("設定 / 密碼").matches());
        assertFalse("竖线不得冒充斜杠", slash.matcher("設定｜密碼").matches());
        assertFalse("缺分隔符不得命中", slash.matcher("設定密碼").matches());

        Pattern backslash = NLSUtils.textPattern("C:\\Users");
        assertTrue("全角反斜杠应命中", backslash.matcher("C:＼Users").matches());
        assertTrue("半角反斜杠原样命中", backslash.matcher("C:\\Users").matches());
        assertFalse("斜杠不得冒充反斜杠", backslash.matcher("C:/Users").matches());
    }

    /** 零宽字符策略（与 getText() 共用 TextNormalizer）：可断行者按空格，词内连接点删除。 */
    @Test
    public void normalizeText_zeroWidthPolicy() {
        assertEquals("零宽空格是可断行点，应按空格处理",
                "Security Privacy", NLSUtils.normalizeText("Security\u200BPrivacy"));
        assertEquals("BOM/零宽不换行空格同样按空格处理",
                "a b", NLSUtils.normalizeText("a\uFEFFb"));
        assertEquals("软连字符是词内断点，应删除而非拆词",
                "cooperate", NLSUtils.normalizeText("co\u00ADoperate"));
    }

    /**
     * 元素内隐藏说明文本（{@code accessHidden} / {@code visHidden*}）会被 {@code getText()} 以空白拼在可见文本
     * 旁边，位置由业务 DOM 决定：挂在尾部或首部都要按「可见文本」语义判过；夹在中间则不行。
     */
    @Test
    public void matchesText_toleratesHiddenA11yTextOnEitherSide() {
        String visible = "Privacy and Security";
        String tail = "Privacy and Security Privacy and Security. This link will open in a new window.";
        String head = "This link will open in a new window. Privacy and Security";
        String middle = "This link Privacy and Security opens in a new window.";

        assertThat("隐藏说明挂在尾部应被容忍", tail, NLSUtils.matchesText(visible));
        assertThat("隐藏说明挂在首部应被容忍", head, NLSUtils.matchesText(visible));
        assertFalse("首部粘连（无空白分隔）不得放行",
                NLSUtils.matchesText(visible).matches("PolicyPrivacy and Security"));
        assertFalse("尾部粘连（无空白分隔）不得放行",
                NLSUtils.matchesText(visible).matches("Privacy and SecurityPolicy"));
        assertFalse("说明夹在中间不算相等——那是模糊语义",
                NLSUtils.matchesText(visible).matches(middle));
        assertThat("夹在中间的场景由 containsText 承担", middle, NLSUtils.containsText(visible));
        assertFalse("可见文本不同不得放行",
                NLSUtils.matchesText(visible).matches("Privacy and Safety"));
    }

    @Test
    public void containsText_matchesEmbeddedExpected() {
        assertThat("动态后缀不应影响包含判定", "Continue (3)", NLSUtils.containsText("Continue"));
        assertThat("标点全/半角不影响包含判定", "確認:取消(是)", NLSUtils.containsText("確認：取消"));
        assertFalse("不包含时不得放行", NLSUtils.containsText("Continue").matches("Cancel"));
    }

    /** 失败信息要同时给出页面原文与归一值：多空格、零宽字符、隐藏说明尾部只在原文里看得见。 */
    @Test
    public void textMatcher_mismatchShowsRawTextAndNormalizedValue() {
        String raw = "  Privacy\tand   Safety\u200B ";
        String message = mismatchMessage(NLSUtils.matchesText("Privacy and Security"), raw);
        assertTrue("应给出页面原文", message.contains("Privacy"));
        assertTrue("应给出归一值标记", message.contains("normalized"));
        assertTrue("归一值应折叠空白并去掉零宽字符", message.contains("Privacy and Safety"));
        assertTrue("包含断言的失败信息同样给出归一值",
                mismatchMessage(NLSUtils.containsText("Welcome"), "  hello  ").contains("normalized"));
        assertFalse("原文与归一值一致时不应重复",
                mismatchMessage(NLSUtils.matchesText("Continue"), "Cancel").contains("normalized"));
    }

    /** 只取 mismatch 描述（不动断言、不产生失败），用于校验失败信息内容。 */
    private static String mismatchMessage(Matcher<String> matcher, String actual) {
        StringDescription description = new StringDescription();
        matcher.describeMismatch(actual, description);
        return description.toString();
    }

    @Test
    public void textPattern_matchesBothFullAndHalfWidth() {
        Pattern p = NLSUtils.textPattern("确认：取消（是）");
        assertTrue("全角标点应命中", p.matcher("确认：取消（是）").matches());
        assertTrue("半角标点应命中", p.matcher("确认:取消(是)").matches());
        assertFalse("内容不同不得命中", p.matcher("确认,取消(是)").matches());

        Pattern qp = NLSUtils.textPattern("请输入“用户名”");
        assertTrue("直引号应命中弯引号正则", qp.matcher("请输入\"用户名\"").matches());
        assertTrue("弯引号原样命中", qp.matcher("请输入“用户名”").matches());

        Pattern nav = NLSUtils.textPattern("「更多」>「設定」");
        assertTrue("分隔符两侧空格应容忍", nav.matcher("「更多」 › 「設定」").matches());
        assertTrue("引号风格差异应命中", nav.matcher("\"更多\">\"設定\"").matches());
        assertFalse("路径内容不同不得命中", nav.matcher("「更多」 › 「重設密碼」").matches());
    }

    @Test
    public void templateRegexSource_replacesPlaceholder() {
        String src = NLSUtils.templateRegexSource("Hi {{name}}");
        assertTrue("模板占位符应编译为正则捕获组", src.contains("(.*?)"));
        assertFalse("模板占位符不应残留 {{name}}", src.contains("{{name}}"));
    }

    /** {@code NlsBundle.getTextByKey(key)} 应等于手写 {@code NLSUtils.visibleText(bind(file).get(key))}，且剥离 HTML。 */
    @Test
    public void bundleGetTextByKey_stripsHtmlAndMatchesManualForm() throws Exception {
        Path dir = Files.createTempDirectory("nls-bundle");
        Path f = dir.resolve("b.nls.json");
        Files.writeString(f, "{\"en\":{\"greet\":\"Hello <b>World</b> &copy;\"}}");
        NLSUtils.setLanguage("en");

        String viaBundle = NLSUtils.bind(f.toString()).getTextByKey("greet");
        String manual = NLSUtils.visibleText(NLSUtils.bind(f.toString()).get("greet"));
        assertEquals("getTextByKey(key) 应等价于手写 visibleText(get(key))", manual, viaBundle);
        assertFalse("应剥离 HTML 标签", viaBundle.contains("<"));
        assertTrue("应解码实体 &copy; -> (c)", viaBundle.contains("(c)"));
        assertTrue(viaBundle.contains("Hello"));
        assertTrue(viaBundle.contains("World"));
    }
}
