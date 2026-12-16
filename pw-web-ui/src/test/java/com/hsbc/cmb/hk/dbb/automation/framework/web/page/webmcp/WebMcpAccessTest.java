package com.hsbc.cmb.hk.dbb.automation.framework.web.page.webmcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpLimits;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.WebMCP;
import com.microsoft.playwright.options.WebMCPTool;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WebMCP 唯一访问层的单元测试：不启动浏览器，验证 frame 归属、覆盖度统计与超时归一。
 *
 * <p>这些不变量决定了 MCP 侧能否安全区分"主 frame 不支持 / 子 frame 读不到 / 该 frame 没有工具"。</p>
 */
public class WebMcpAccessTest {

    @Test
    public void listingCarriesMainAndChildFrameIdentity() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        Frame child = frame("https://example.test/embedded");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main, child));
        when(main.webmcp().tools(any())).thenReturn(List.of(raw("page_status", "page tool")));
        when(child.webmcp().tools(any())).thenReturn(List.of(raw("embedded_status", "child tool")));

        WebMcpListing listing = WebMcpAccess.listing(page, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);

        assertTrue(listing.supported());
        assertEquals(2, listing.frames());
        assertEquals(0, listing.framesFailed());
        assertEquals(2, listing.tools().size());
        WebMcpTool pageTool = listing.tools().get(0);
        assertEquals(WebMcpTool.MAIN_FRAME, pageTool.frame());
        assertEquals("https://example.test/app", pageTool.frameUrl());
        WebMcpTool childTool = listing.tools().get(1);
        assertEquals("frame-1", childTool.frame());
        assertEquals("https://example.test/embedded", childTool.frameUrl());
    }

    @Test
    public void listingBindsFrameInstanceIdentityNotJustRefAndUrl() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        Frame childA = frame("https://example.test/embedded");
        Frame childB = frame("https://example.test/embedded");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main, childA));
        when(main.webmcp().tools(any())).thenReturn(List.of());
        when(childA.webmcp().tools(any())).thenReturn(List.of(raw("embedded_status", "child A")));

        WebMcpListing first = WebMcpAccess.listing(page, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        WebMcpTool toolA = first.tools().stream()
                .filter(tool -> "frame-1".equals(tool.frame())).findFirst().orElseThrow();

        //  frame 顺序重排：同一个 frame-1 引用现在落到另一个物理 frame，URL 与工具名都不变。
        when(page.frames()).thenReturn(List.of(main, childB));
        when(childB.webmcp().tools(any())).thenReturn(List.of(raw("embedded_status", "child B")));
        WebMcpListing second = WebMcpAccess.listing(page, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        WebMcpTool toolB = second.tools().stream()
                .filter(tool -> "frame-1".equals(tool.frame())).findFirst().orElseThrow();

        assertEquals("引用相同", toolA.frame(), toolB.frame());
        assertEquals("URL 相同", toolA.frameUrl(), toolB.frameUrl());
        assertFalse("同 URL 不同 frame 实例必须携带不同身份标识",
                java.util.Objects.equals(toolA.frameIdentity(), toolB.frameIdentity()));
    }

    @Test
    public void childFrameFailureIsCountedNotSwallowed() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        Frame broken = frame("https://example.test/embedded");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main, broken));
        when(main.webmcp().tools(any())).thenReturn(List.of(raw("page_status", "page tool")));
        when(broken.webmcp().tools(any())).thenThrow(new IllegalStateException("cross-origin"));

        WebMcpListing listing = WebMcpAccess.listing(page, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);

        assertTrue("子 frame 失败不影响已读到的工具", listing.supported());
        assertEquals(1, listing.tools().size());
        assertEquals(2, listing.frames());
        assertEquals(1, listing.framesFailed());
        assertEquals(1, listing.framesScanned());
    }

    @Test
    public void mainFrameFailureMarksUnsupported() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main));
        when(main.webmcp().tools(any())).thenThrow(new UnsupportedOperationException("WebMCP disabled"));

        WebMcpListing listing = WebMcpAccess.listing(page, WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);

        assertFalse("主 frame 探测失败即能力不可用", listing.supported());
        assertTrue("必须给出原因", listing.reason().contains("WebMCP disabled"));
        assertTrue(listing.tools().isEmpty());
    }

    @Test
    public void zeroTimeoutIsNormalizedToBoundedDefault() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main));
        when(main.webmcp().tools(any())).thenReturn(List.of());

        WebMcpAccess.listing(page, 0L);

        ArgumentCaptor<WebMCP.ToolsOptions> captor = ArgumentCaptor.forClass(WebMCP.ToolsOptions.class);
        verify(main.webmcp()).tools(captor.capture());
        assertNotNull("必须显式设置超时", captor.getValue().timeout);
        assertTrue("0 不得被解释为无超时", captor.getValue().timeout > 0);
        assertTrue("超时必须收敛到固定上限",
                captor.getValue().timeout <= WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
    }

    @Test
    public void frameResolutionIsStrictAndRejectsStaleReferences() {
        Page page = mock(Page.class);
        Frame main = frame("https://example.test/app");
        Frame child = frame("https://example.test/embedded");
        when(page.mainFrame()).thenReturn(main);
        when(page.frames()).thenReturn(List.of(main, child));

        assertSame(main, WebMcpAccess.resolveFrame(page, "main"));
        assertSame(main, WebMcpAccess.resolveFrame(page, null));
        assertSame(child, WebMcpAccess.resolveFrame(page, "frame-1"));
        assertNull("越界索引必须失效", WebMcpAccess.resolveFrame(page, "frame-9"));
        assertNull("非法引用必须失效", WebMcpAccess.resolveFrame(page, "child"));
        assertNull("主 frame 索引不得被子 frame 调用复用", WebMcpAccess.resolveFrame(page, "frame-0"));
    }

    @Test
    public void pageReportedErrorStaysFailure() {
        WebMcpCallResult failed = WebMcpAccess.toCallResult(
                Map.of("isError", true, "content", List.of()));
        assertTrue(failed.isError());
        assertTrue(failed.text().contains("\"isError\":true"));

        WebMcpCallResult ok = WebMcpAccess.toCallResult(Map.of("content", List.of()));
        assertFalse(ok.isError());
    }

    private static Frame frame(String url) {
        Frame frame = mock(Frame.class);
        when(frame.url()).thenReturn(url);
        when(frame.webmcp()).thenReturn(mock(WebMCP.class));
        return frame;
    }

    private static WebMCPTool raw(String name, String description) {
        WebMCPTool tool = new WebMCPTool();
        tool.name = name;
        tool.description = description;
        return tool;
    }
}
