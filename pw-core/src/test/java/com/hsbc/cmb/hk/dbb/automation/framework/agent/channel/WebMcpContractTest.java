package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
        String text = emoji.repeat(WebMcpLimits.MAX_RESULT_CHARS);

        WebMcpCallResult result = WebMcpCallResult.ok(text);
        assertTrue(result.truncated());
        assertEquals(WebMcpLimits.MAX_RESULT_CHARS + 1, result.text().length());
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
