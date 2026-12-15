package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * WebMCP 契约的边界测试：默认实现必须 fail-closed，页面自述元数据必须有界且可识别截断。
 */
public class WebMcpContractTest {

    @Test
    public void channelWithoutWebMcpSupportReportsUnavailableInsteadOfThrowing() {
        BrowserCommandChannel channel = new SnapshotOnlyChannel();

        WebMcpListing listing = channel.webMcpTools(WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        assertFalse("未实现 WebMCP 的通道必须报告不支持", listing.supported());
        assertFalse("不支持必须给出原因", listing.reason().isBlank());
        assertTrue("不支持时不得伪造工具列表", listing.tools().isEmpty());

        WebMcpCallResult result = channel.callWebMcpTool("anything", Map.of(),
                WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS);
        assertTrue("未实现 WebMCP 的通道调用必须失败，绝不伪装成功", result.isError());
    }

    @Test
    public void toolMetadataIsBoundedAndTruncationIsExplicit() {
        String longSchema = "{\"type\":\"object\",\"properties\":{\"a\":\""
                + "x".repeat(WebMcpLimits.MAX_SCHEMA_CHARS) + "\"}}";
        WebMcpTool tool = WebMcpTool.of("page_tool", "  describe  ", longSchema,
                new WebMcpToolHints(null, true, null));

        assertEquals("工具名必须按原样保留（用于匹配页面调用身份）", "page_tool", tool.name());
        assertEquals("describe", tool.description());
        assertEquals(WebMcpLimits.MAX_SCHEMA_CHARS + 1, tool.inputSchemaJson().length());
        assertTrue("截断必须显式标记", tool.inputSchemaTruncated());
        assertEquals(Boolean.TRUE, tool.hints().untrustedContent());
        assertEquals("未声明的提示必须保持 null（不能被当作 false）", null, tool.pageReadOnlyHint());
    }

    @Test
    public void toolWithoutNameIsRejected() {
        try {
            WebMcpTool.of("   ", "", "", WebMcpToolHints.unknown());
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("name"));
            return;
        }
        throw new AssertionError("无名工具不可能是可调用工具，必须在构造期拒绝");
    }

    @Test
    public void overLongToolNameIsRejectedInsteadOfTruncated() {
        String name = "tool_" + "x".repeat(WebMcpLimits.MAX_NAME_CHARS);
        try {
            WebMcpTool.of(name, "", "", WebMcpToolHints.unknown());
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("exceeds"));
            return;
        }
        throw new AssertionError("超长工具名不得被截断成假名字，必须在构造期拒绝");
    }

    @Test
    public void callResultTruncationIsFlaggedAndDoesNotSplitSurrogatePair() {
        String emoji = "😀"; // 代理对，长度 2
        //  前置一个 ASCII，使截断边界 charAt(end-1) 正好是高位代理，真正触发守卫分支。
        String text = "x" + emoji.repeat(WebMcpLimits.MAX_RESULT_CHARS);

        WebMcpCallResult result = WebMcpCallResult.ok(text);
        assertTrue(result.truncated());
        assertEquals("守卫回退一个 char，结果长度为上限而非上限+1",
                WebMcpLimits.MAX_RESULT_CHARS, result.text().length());
        assertEquals('…', result.text().charAt(result.text().length() - 1));
        assertTrue("截断不得留下半个代理对",
                Character.isLowSurrogate(result.text().charAt(result.text().length() - 2)));
    }

    @Test
    public void timeoutIsAlwaysPositiveSoCallsCannotBlockForever() {
        assertEquals("0 必须收敛到回退值", WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS,
                WebMcpLimits.positiveTimeout(0L, WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS));
        assertEquals("负数必须收敛到回退值", WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS,
                WebMcpLimits.positiveTimeout(-5L, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS));
        assertEquals(1L, WebMcpLimits.positiveTimeout(-5L, 0L));
        assertEquals(250L, WebMcpLimits.positiveTimeout(250L, WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS));
    }

    @Test
    public void mainFrameIsTheDefaultFrameIdentity() {
        WebMcpTool tool = WebMcpTool.of("page_tool", "", "", WebMcpToolHints.unknown());

        assertEquals(WebMcpTool.MAIN_FRAME, tool.frame());
        assertTrue(tool.mainFrame());
        assertEquals(WebMcpTool.callKey(WebMcpTool.MAIN_FRAME, "page_tool"), tool.callKey());

        WebMcpTool child = WebMcpTool.of("page_tool", "", "", WebMcpToolHints.unknown(),
                "frame-2", "https://example.test/embedded");
        assertFalse("跨 frame 同名工具必须有不同的调用身份", tool.callKey().equals(child.callKey()));
        assertEquals("frame-2", child.frame());
    }

    @Test
    public void frameUrlDigestCoversSuffixBeyondDisplayTruncation() {
        String prefix = "https://example.test/" + "x".repeat(WebMcpLimits.MAX_FRAME_URL_CHARS);
        WebMcpTool one = WebMcpTool.of("page_tool", "", "", WebMcpToolHints.unknown(),
                WebMcpTool.MAIN_FRAME, prefix + "?tenant=one");
        WebMcpTool two = WebMcpTool.of("page_tool", "", "", WebMcpToolHints.unknown(),
                WebMcpTool.MAIN_FRAME, prefix + "?tenant=two");

        assertEquals("展示用 URL 仍必须有界（含截断省略号）",
                WebMcpLimits.MAX_FRAME_URL_CHARS + 1, one.frameUrl().length());
        assertEquals("两个 URL 的展示值相同，测试才有意义", one.frameUrl(), two.frameUrl());
        assertNotEquals("尾部差异不能被展示截断吞掉", one.frameUrlDigest(), two.frameUrlDigest());
    }

    @Test
    public void listingReportsFrameCoverageHonestly() {
        WebMcpListing listing = WebMcpListing.of(List.of(), false, 3, 1);

        assertEquals(3, listing.frames());
        assertEquals(1, listing.framesFailed());
        assertEquals(2, listing.framesScanned());
        assertEquals("失败数不得超过尝试数", 2, WebMcpListing.of(List.of(), false, 2, 9).framesFailed());
    }

    @Test
    public void channelRefusesNonMainFrameWhenItOnlyKnowsMainFrame() {
        BrowserCommandChannel channel = new SnapshotOnlyChannel();

        assertTrue(channel.callWebMcpTool("x", Map.of(), 1000L).isError());
        WebMcpCallResult child = channel.callWebMcpTool("frame-1", "x", Map.of(), 1000L);
        assertTrue("不感知 frame 的通道不得把子 frame 调用打到主 frame", child.isError());
        assertTrue(child.text().contains("frame-1"));
    }

    @Test
    public void listingIsImmutable() {
        WebMcpListing listing = WebMcpListing.of(List.of(
                WebMcpTool.of("a", "", "", WebMcpToolHints.unknown())), false);
        try {
            listing.tools().add(WebMcpTool.of("b", "", "", WebMcpToolHints.unknown()));
        } catch (UnsupportedOperationException e) {
            return;
        }
        throw new AssertionError("工具列表必须不可变");
    }

    /** 只为证明"未覆写即不可用"，不参与任何真实执行。 */
    private static final class SnapshotOnlyChannel implements BrowserCommandChannel {
        @Override
        public Snapshot snapshot() {
            return new Snapshot("file:///fixture.html", List.of());
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }
    }
}
