package com.hsbc.cmb.hk.dbb.automation.framework.web.page.recording;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElement;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.WebMCP;
import com.microsoft.playwright.options.WebMCPTool;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 专属 UT：验证 {@link PageRecorder}（Layer B 录制门面）。
 * 用浏览器无关的 fake {@link BasePage} 子类（覆写 {@code element}）验证录制+委托，避免启动真实浏览器。
 */
public class PageRecorderTest {

    private static final String RECORDING_KEY = "framework.recording.enabled";
    private String prevRecording;

    @Before
    public void setUp() {
        prevRecording = System.getProperty(RECORDING_KEY);
        System.setProperty(RECORDING_KEY, "true"); // 开启录制开关，使 per-page 测试数据被写入
    }

    @After
    public void tearDown() {
        // 显式恢复默认值：Serenity 配置快照会让 clearProperty 无法回落到默认值
        System.setProperty(RECORDING_KEY, prevRecording == null ? "true" : prevRecording);
    }

    /** 浏览器无关的 fake BasePage：仅作真实 BasePage 子类（无浏览器初始化）。 */
    static final class FakePage extends BasePage {
    }

    /** 提供 WebMCP 所需裸 Page 的 fake，不触发浏览器启动。 */
    static final class McpPage extends BasePage {
        private final Page page;

        McpPage(Page page) {
            this.page = page;
        }

        @Override
        public Page getPageRaw() {
            return page;
        }
    }

    @Test
    public void element_recordsAndDelegates() {
        PageRecorder recorder = new PageRecorder();
        FakePage bp = new FakePage();

        PageElement result = recorder.element(bp, "#submit");

        // 录制门面直接构造 PageElement 包裹选择器（避免回调 bp.element 形成递归），返回值透传
        assertNotNull("element must return a PageElement wrapping the selector", result);
        assertEquals("#submit", recorder.recorder().getRecordingTestData("lastActionElement"));
    }

    @Test
    public void recorder_isPerInstance() {
        PageRecorder a = new PageRecorder();
        PageRecorder b = new PageRecorder();
        assertNotNull(a.recorder());
        assertNotSame("each page recorder holds its own per-page state", a.recorder(), b.recorder());
    }

    @Test
    public void webMcpTools_passesTimeoutAndRecordsResult() {
        Page page = mock(Page.class);
        WebMCP mcp = mock(WebMCP.class);
        when(page.webmcp()).thenReturn(mcp);
        WebMCPTool tool = new WebMCPTool();
        tool.name = "checkout";
        when(mcp.tools(org.mockito.ArgumentMatchers.<WebMCP.ToolsOptions>any())).thenReturn(List.of(tool));
        PageRecorder recorder = new PageRecorder();

        List<WebMCPTool> tools = recorder.webMcpTools(new McpPage(page), 1500.0);

        assertEquals(1, tools.size());
        assertEquals("checkout", tools.get(0).name);
        ArgumentCaptor<WebMCP.ToolsOptions> captor = ArgumentCaptor.forClass(WebMCP.ToolsOptions.class);
        verify(mcp).tools(captor.capture());
        assertEquals(Double.valueOf(1500.0), captor.getValue().timeout);
        assertEquals(Double.valueOf(1500.0), recorder.recorder().getRecordingTestData("webMcpTools"));
    }

    @Test
    public void callWebMcpTool_passesInputAndTimeout_thenRecordsToolName() {
        Page page = mock(Page.class);
        WebMCP mcp = mock(WebMCP.class);
        when(page.webmcp()).thenReturn(mcp);
        Map<String, Object> input = Map.of("id", 7);
        Map<String, Object> result = Map.of("content", "ok");
        when(mcp.callTool(eq("submit"), eq(input), org.mockito.ArgumentMatchers.<WebMCP.CallToolOptions>any()))
                .thenReturn(result);
        PageRecorder recorder = new PageRecorder();

        Object actual = recorder.callWebMcpTool(new McpPage(page), "submit", input, 2500.0);

        assertSame(result, actual);
        ArgumentCaptor<WebMCP.CallToolOptions> captor = ArgumentCaptor.forClass(WebMCP.CallToolOptions.class);
        verify(mcp).callTool(eq("submit"), eq(input), captor.capture());
        assertEquals(Double.valueOf(2500.0), captor.getValue().timeout);
        assertEquals("submit", recorder.recorder().getRecordingTestData("callWebMcpTool"));
    }
}
