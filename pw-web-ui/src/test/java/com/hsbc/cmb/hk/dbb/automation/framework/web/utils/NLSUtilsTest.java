package com.hsbc.cmb.hk.dbb.automation.framework.web.utils;

import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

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
    public void normalizePunctuation_fullWidthAndHalfWidthConverge() {
        assertEquals("NFKC 全角标点应收敛为半角", "Hello,World!",
                NLSUtils.normalizePunctuation("Hello，World！"));
        assertEquals("CJK 句号/顿号/分号应收敛", "a.b,c;d",
                NLSUtils.normalizePunctuation("a。b、c；d"));
        assertEquals("弯引号应收敛为直引号", "\"abc\" 'def'",
                NLSUtils.normalizePunctuation("“abc” ‘def’"));
        assertTrue("直引号形态归一后应与弯引号相等",
                NLSUtils.equalsIgnoringPunctuation("“abc”", "\"abc\""));
        assertTrue("全角/半角逗号归一后应相等",
                NLSUtils.equalsIgnoringPunctuation("用户名，密码", "用户名,密码"));
        assertFalse("非标点字符差异不得被吞掉",
                NLSUtils.equalsIgnoringPunctuation("用户名", "用户明"));
        assertTrue("包含判断也应标点兼容",
                NLSUtils.containsIgnoringPunctuation("请不要使用下列符号：* / ? &", "下列符号:"));
    }

    @Test
    public void normalizePunctuation_doesNotTouchWhitespaceOrHtmlValue() {
        assertEquals("归一化不应折叠空白", "a  b", NLSUtils.normalizePunctuation("a  b"));
        assertEquals("null 输入返回空串", "", NLSUtils.normalizePunctuation(null));
    }

    /** 真实 NLS 文案「。 (備註：...)」：句号后空格是原文一部分，归一/正则都必须原样保留，不得吞掉。 */
    @Test
    public void punctuationInsensitive_keepsSpaceAfterPeriod() {
        String nlsText = "你錯誤輸入短訊驗證碼的次數已達到上限，請返回登入頁面重設密碼及保安問題。 (備註：E001)";
        String normalized = NLSUtils.normalizePunctuation(nlsText);
        assertTrue("句号改半角但后随空格必须保留", normalized.contains(". (備註:E001)"));
        assertTrue("原文含空格形态应命中", NLSUtils.equalsIgnoringPunctuation(nlsText, nlsText));
        assertTrue("半角句号+空格也应兼容", NLSUtils.equalsIgnoringPunctuation(
                nlsText, "你錯誤輸入短訊驗證碼的次數已達到上限,請返回登入頁面重設密碼及保安問題. (備註:E001)"));

        java.util.regex.Pattern p = NLSUtils.punctuationInsensitivePattern(nlsText, true);
        assertTrue("Pattern 应保留句号后空格并匹配原文", p.matcher(nlsText).matches());
        assertTrue("Pattern 应匹配半角标点形态", p.matcher(
                "你錯誤輸入短訊驗證碼的次數已達到上限,請返回登入頁面重設密碼及保安問題. (備註:E001)").matches());
        assertFalse("吞掉句号后空格的形态不应命中（空格是原文）", p.matcher(
                "你錯誤輸入短訊驗證碼的次數已達到上限,請返回登入頁面重設密碼及保安問題.(備註:E001)").matches());
    }

    @Test
    public void punctuationInsensitiveRegex_matchesBothFullAndHalfWidth() {
        String src = NLSUtils.punctuationInsensitiveRegexSource("确认：取消（是）");
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("^(?:" + src + ")$");
        assertTrue("全角标点应命中", p.matcher("确认：取消（是）").matches());
        assertTrue("半角标点应命中", p.matcher("确认:取消(是)").matches());
        assertFalse("内容不同不得命中", p.matcher("确认,取消(是)").matches());

        String quoteSrc = NLSUtils.punctuationInsensitiveRegexSource("请输入“用户名”");
        java.util.regex.Pattern qp = java.util.regex.Pattern.compile(quoteSrc);
        assertTrue("直引号应命中弯引号正则", qp.matcher("请输入\"用户名\"").matches());
        assertTrue("弯引号原样命中", qp.matcher("请输入“用户名”").matches());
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
