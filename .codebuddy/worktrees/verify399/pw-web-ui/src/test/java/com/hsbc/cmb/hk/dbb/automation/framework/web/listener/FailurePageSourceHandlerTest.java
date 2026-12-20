package com.hsbc.cmb.hk.dbb.automation.framework.web.listener;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 失败页源码采集：CSS 内联（离线保真）+ base href 注入（兜底回源站）。 */
public class FailurePageSourceHandlerTest {

    @Test
    public void injectsBaseAtHeadStartBeforeAnyStylesheet() {
        String html = "<!doctype html><html><head><title>T</title>"
                + "<link rel='stylesheet' href='/static/css/main.css'></head>"
                + "<body><div id='x'>hi</div></body></html>";
        String out = FailurePageSourceHandler.injectBase(html, "https://site.test/login?a=1");

        assertTrue(out.contains("<base href=\"https://site.test/login?a=1/\">"));
        assertTrue(out.indexOf("<base") < out.indexOf("</head>"));
        // 回归：base 必须早于 CSS link，否则根相对样式在解析 link 时按报告 origin 解析 → 404 无样式。
        assertTrue(out.indexOf("<base") < out.indexOf("stylesheet"));
        assertTrue(out.contains("<!doctype html>"));
        assertTrue(out.contains("<div id='x'>hi</div>"));
        assertTrue(out.contains("</html>"));
    }

    @Test
    public void escapesUrlSpecialChars() {
        String html = "<html><head></head><body></body></html>";
        String out = FailurePageSourceHandler.injectBase(html, "https://site.test/p?a=1&b=\"2\"");
        assertTrue(out.contains("<base href=\"https://site.test/p?a=1&amp;b=&quot;2&quot;/\">"));
    }

    @Test
    public void injectsBaseWhenNoHead() {
        String html = "<div>fragment</div>";
        String out = FailurePageSourceHandler.injectBase(html, "https://site.test/");
        assertTrue(out.contains("<base href=\"https://site.test/\">"));
        assertTrue(out.contains("<div>fragment</div>"));
    }

    @Test
    public void noBaseForBlankUrl() {
        String html = "<html><head></head></html>";
        assertEquals(html, FailurePageSourceHandler.injectBase(html, "  "));
        assertEquals(html, FailurePageSourceHandler.injectBase(html, null));
    }

    @Test
    public void absolutizeCssUrlsResolvesRelativeToCssFile() {
        String css = "body{background:url(../img/bg.png)}"
                + "@import 'theme.css';"
                + "x{background:url(\"https://cdn.test/x.png\")}";
        String out = FailurePageSourceHandler.absolutizeCssUrls(css, "https://site.test/static/css/main.css");

        assertTrue(out.contains("url(../img/bg.png)") == false); // 已被改写
        assertTrue(out.contains("url(https://site.test/static/img/bg.png)"));
        assertTrue(out.contains("@import 'https://site.test/static/css/theme.css'"));
        assertTrue(out.contains("url(\"https://cdn.test/x.png\")")); // 绝对 URL 不变
    }

    @Test
    public void inlineStylesheetsKeepsHtmlWhenNoPageUrl() {
        String html = "<html><head><link rel='stylesheet' href='/a.css'></head><body>x</body></html>";
        assertEquals(html, FailurePageSourceHandler.inlineStylesheets(html, null));
        assertEquals(html, FailurePageSourceHandler.inlineStylesheets(html, "  "));
    }

    @Test
    public void inlineStylesheetsLeavesLinkOnFetchFailure() {
        // 指向不可达地址：抓取失败应保留原 link（由 base 兜底），且 HTML 其余部分不变。
        String link = "<link rel='stylesheet' href='http://127.0.0.1:1/none.css'>";
        String html = "<html><head>" + link + "</head><body>x</body></html>";
        String out = FailurePageSourceHandler.inlineStylesheets(html, "http://127.0.0.1:1/page");

        assertTrue(out.contains(link));       // 原 link 保留
        assertFalse(out.contains("<style>")); // 未错误地内联空内容
    }
}
