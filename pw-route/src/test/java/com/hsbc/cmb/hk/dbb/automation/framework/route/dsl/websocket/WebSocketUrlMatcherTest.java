package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import org.junit.Test;

import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * WebSocket URL 匹配器单元测试（不依赖 Mockito）：
 * 用户只写路径（不写 {@code **}）时由框架层按 URL path 匹配；完整 URL glob 与正则仍保持原有能力。
 */
public class WebSocketUrlMatcherTest {

    @Test
    public void pathPatternMatchesAnyHostSchemeAndIgnoresQueryAndFragment() {
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile("/ws/echo");
        assertEquals("/ws/echo", matcher.key());
        assertTrue(matcher.matches("ws://127.0.0.1:8900/ws/echo"));
        assertTrue(matcher.matches("wss://example.com/ws/echo?token=abc#frag"));
        assertFalse(matcher.matches("ws://127.0.0.1:8900/ws/echo/extra"));
        assertFalse(matcher.matches("ws://127.0.0.1:8900/prefix/ws/echo"));
        assertFalse(matcher.matches("ws://127.0.0.1:8900/ws/other"));
    }

    @Test
    public void pathWithoutLeadingSlashIsNormalized() {
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile("ws/echo");
        assertEquals("/ws/echo", matcher.key());
        assertTrue(matcher.matches("ws://127.0.0.1:8900/ws/echo?x=1"));
        assertFalse(matcher.matches("ws://127.0.0.1:8900/ws/echo/child"));
    }

    @Test
    public void pathWildcardsAndLegacyDoubleStarPrefixStillWork() {
        WebSocketUrlMatcher single = WebSocketUrlMatcher.compile("/ws/*");
        assertTrue(single.matches("ws://host/ws/echo"));
        assertFalse(single.matches("ws://host/ws/echo/child"));

        WebSocketUrlMatcher nested = WebSocketUrlMatcher.compile("/ws/**");
        assertTrue(nested.matches("ws://host/ws/echo"));
        assertTrue(nested.matches("ws://host/ws/echo/child"));
        assertFalse(nested.matches("ws://host/other/ws/echo"));

        WebSocketUrlMatcher legacy = WebSocketUrlMatcher.compile("**/ws/echo");
        assertTrue(legacy.matches("ws://host/ws/echo"));
        assertTrue(legacy.matches("ws://host/prefix/ws/echo"));
        assertFalse(legacy.matches("ws://host/ws/other"));
    }

    @Test
    public void fullUrlGlobAndPatternStillMatchEntireUrl() {
        WebSocketUrlMatcher fullUrl = WebSocketUrlMatcher.compile("wss://example.com/ws/**");
        assertTrue(fullUrl.matches("wss://example.com/ws/a/b?x=1"));
        assertFalse(fullUrl.matches("wss://other.com/ws/a"));
        assertFalse(fullUrl.matches("ws://example.com/ws/a"));

        WebSocketUrlMatcher regex = WebSocketUrlMatcher.compile(
                Pattern.compile("wss://example\\.com/ws/echo\\?.*"));
        assertTrue(regex.matches("wss://example.com/ws/echo?x=1"));
        assertFalse(regex.matches("wss://example.com/ws/echo"));
    }

    @Test
    public void pathExtractionHandlesRootIpv6AndMissingPath() {
        assertEquals("/", WebSocketUrlMatcher.pathOf("ws://127.0.0.1:8900"));
        assertEquals("/", WebSocketUrlMatcher.pathOf("ws://127.0.0.1:8900?x=1"));
        assertEquals("/ws/echo", WebSocketUrlMatcher.pathOf("ws://[::1]:8900/ws/echo?x=1#f"));
        assertEquals("/", WebSocketUrlMatcher.pathOf(null));
    }

    @Test
    public void pathExtractionDoesNotTreatSlashInsideQueryOrFragmentAsPath() {
        assertEquals("/", WebSocketUrlMatcher.pathOf("ws://host?redirect=/ws/echo"));
        assertEquals("/", WebSocketUrlMatcher.pathOf("ws://host#frag/ws/echo"));
        assertEquals("/ws/echo", WebSocketUrlMatcher.pathOf("ws://host/ws/echo?redirect=/ws/other"));
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile("/ws/echo");
        assertFalse(matcher.matches("ws://host?redirect=/ws/echo"));
        assertFalse(matcher.matches("ws://host#frag/ws/echo"));
    }

    @Test
    public void bracePathWithoutLeadingSlashIsNormalizedAndBothFormsMatch() {
        WebSocketUrlMatcher brace = WebSocketUrlMatcher.compile("{ws,wss}/echo");
        assertEquals("{/ws,/wss}/echo", brace.key());
        assertTrue(brace.matches("ws://host/ws/echo"));
        assertTrue(brace.matches("wss://host/wss/echo"));
        assertFalse(brace.matches("ws://host/other/echo"));

        WebSocketUrlMatcher withSlash = WebSocketUrlMatcher.compile("{/ws,/wss}/echo");
        assertEquals("{/ws,/wss}/echo", withSlash.key());
        assertTrue(withSlash.matches("ws://host/ws/echo"));
        assertTrue(withSlash.matches("wss://host/wss/echo"));

        WebSocketUrlMatcher withStar = WebSocketUrlMatcher.compile("{*/ws,*/wss}/echo");
        assertEquals("{*/ws,*/wss}/echo", withStar.key());
        assertTrue(withStar.matches("ws://host/ws/echo"));
        assertTrue(withStar.matches("wss://host/wss/echo"));
    }

    @Test
    public void queryLikePathPatternIsRejectedButGlobQuestionMarkStillWorks() {
        assertIllegal(() -> WebSocketUrlMatcher.compile("/ws/echo?token=1"), "query string");
        assertIllegal(() -> WebSocketUrlMatcher.compile("/ws/echo?token=1&x=2"), "query string");
        assertIllegal(() -> WebSocketUrlMatcher.compile("/ws/a?foo/bar=baz"), "query string");
        WebSocketUrlMatcher wildcard = WebSocketUrlMatcher.compile("/ws/ech?");
        assertTrue(wildcard.matches("ws://host/ws/echo"));
        assertFalse(wildcard.matches("ws://host/ws/ech"));
    }

    @Test
    public void fullUrlSchemeIsValidatedNormalizedAndGlobSchemeStillAllowed() {
        assertIllegal(() -> WebSocketUrlMatcher.compile("http://host/ws"), "ws:// or wss://");
        assertTrue(WebSocketUrlMatcher.compile("ws://host/ws/echo")
                .matches("ws://host/ws/echo"));
        assertTrue(WebSocketUrlMatcher.compile("wss://host/ws/**")
                .matches("wss://host/ws/a/b"));
        WebSocketUrlMatcher uppercase = WebSocketUrlMatcher.compile("WSS://host/ws/echo");
        assertEquals("wss://host/ws/echo", uppercase.key());
        assertTrue(uppercase.matches("wss://host/ws/echo"));
        assertTrue(WebSocketUrlMatcher.compile("{ws,wss}://host/ws/echo")
                .matches("ws://host/ws/echo"));
    }

    @Test
    public void overlapsDetectsExactGlobIntersectionAcrossWildcardPositions() {
        assertTrue(WebSocketUrlMatcher.compile("/ws/*/echo")
                .overlaps(WebSocketUrlMatcher.compile("/ws/foo/*")));
        assertTrue(WebSocketUrlMatcher.compile("wss://host/ws/*/echo")
                .overlaps(WebSocketUrlMatcher.compile("wss://host/ws/foo/*")));
        assertTrue(WebSocketUrlMatcher.compile("/ws/*")
                .overlaps(WebSocketUrlMatcher.compile("/ws/echo")));
        assertTrue(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile("**/ws/echo")));
        assertTrue(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile("ws://127.0.0.1:8900/ws/echo")));
        assertTrue(WebSocketUrlMatcher.compile("/ws/echo/child")
                .overlaps(WebSocketUrlMatcher.compile("wss://host/ws/**")));
        assertTrue(WebSocketUrlMatcher.compile("/{ws,wss}/echo")
                .overlaps(WebSocketUrlMatcher.compile("/wss/echo")));
        assertTrue(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile(Pattern.compile(".*/ws/echo.*"))));
        assertTrue("正则语义重叠不可判定时按保守策略视为重叠",
                WebSocketUrlMatcher.compile(Pattern.compile(".*/ws/a.*"))
                        .overlaps(WebSocketUrlMatcher.compile(Pattern.compile(".*/ws/b.*"))));
    }

    @Test
    public void overlapsDoesNotReportDisjointRules() {
        assertFalse(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile("/ws/other")));
        assertFalse(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile("/ws/echo/child")));
        assertFalse(WebSocketUrlMatcher.compile("/ws/*/echo")
                .overlaps(WebSocketUrlMatcher.compile("/ws/foo")));
        assertFalse(WebSocketUrlMatcher.compile("/ws/echo")
                .overlaps(WebSocketUrlMatcher.compile("wss://host/other/**")));
    }

    @Test
    public void invalidGlobIsRejectedAtCompileWithClearError() {
        assertIllegal(() -> WebSocketUrlMatcher.compile(" "), "blank");
        assertIllegal(() -> WebSocketUrlMatcher.compile("wss://mock/{bad"), "unmatched");
        assertIllegal(() -> WebSocketUrlMatcher.compile("wss://mock/bad}"), "unmatched");
        assertIllegal(() -> WebSocketUrlMatcher.compile("wss://mock/{a{b}}"), "nested");
        assertIllegal(() -> WebSocketUrlMatcher.compile(123), "String or Pattern");
    }

    private static void assertIllegal(Runnable runnable, String expectedMessagePart) {
        try {
            runnable.run();
            fail("非法 WebSocket 匹配模式必须在编译阶段 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue("错误信息应包含 \"" + expectedMessagePart + "\"，实际=" + expected.getMessage(),
                    expected.getMessage().contains(expectedMessagePart));
        }
    }
}