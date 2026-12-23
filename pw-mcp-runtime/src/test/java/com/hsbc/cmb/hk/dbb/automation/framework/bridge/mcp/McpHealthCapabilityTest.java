package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw/health} 的<b>能力面</b>契约：{@code ok} 不再只看生命周期。
 *
 * <p>起因是一次真实现场：浏览器会话靠超时置毒后，{@code pw/health} 仍回 {@code ok=true}
 * （生命周期确实还是 RUNNING），运维脚本据此判断"还能继续调"，实际每一次 browser 工具都被拒。
 * 现在 {@code ok} 与 {@code tools/list} 同一份推导（{@link ToolInvoker#view}），
 * 并且带 {@code degraded} + {@code reasons}，让"能干活 / 不能干活 / 为什么"一次说清。</p>
 *
 * <p>口径边界：<b>置毒</b>（运行中坏掉）才算降级；<b>未启用</b>（装配时没装浏览器）只是配置，
 * 不该让健康检查变红，否则纯 API 部署永远报警。</p>
 */
public class McpHealthCapabilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode health(ToolInvoker.Capabilities caps) throws Exception {
        JsonNode request = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"pw/health\"}");
        return McpStdioServer.healthSnapshot(request, null, null, null, null, null, null,
                ToolInvoker.view(caps)).path("result");
    }

    @Test
    public void poisonedBrowserTurnsHealthRedWithReason() throws Exception {
        BrowserToolAdapter browser = BrowserToolAdapter.unavailable();
        browser.poison("session cleanup timed out");

        JsonNode result = health(AdapterToolInvoker.capabilitiesOf(browser, null));

        assertFalse("置毒后 ok 必须为 false，否则运维会继续打注定失败的调用",
                result.path("ok").asBoolean());
        assertTrue(result.path("degraded").asBoolean());
        assertFalse("能力面要与 ok 同口径", result.path("capabilities").path("browserUsable").asBoolean());
        String reasons = result.path("reasons").toString();
        assertTrue("降级原因必须带出置毒原文: " + reasons, reasons.contains("session cleanup timed out"));
    }

    @Test
    public void poisonReasonIsSanitizedBeforeLeavingHealthSnapshot() throws Exception {
        BrowserToolAdapter browser = BrowserToolAdapter.unavailable();
        browser.poison("failed at C:\\Users\\alice\\secret.txt with token=abc123xyz");

        JsonNode result = health(AdapterToolInvoker.capabilitiesOf(browser, null));

        String reasons = result.path("reasons").get(0).asText();
        assertFalse("健康断面不得把 Windows 本地路径回显给客户端: " + reasons,
                reasons.contains("C:\\Users\\alice"));
        assertFalse("健康断面不得把密钥赋值回显给客户端: " + reasons,
                reasons.contains("abc123xyz"));
    }

    @Test
    public void browserSimplyNotEnabledIsNotDegraded() throws Exception {
        JsonNode result = health(AdapterToolInvoker.capabilitiesOf(BrowserToolAdapter.unavailable(), null));

        assertTrue("没装浏览器只是配置，不该报红", result.path("ok").asBoolean());
        assertFalse(result.path("degraded").asBoolean());
        assertEquals("没降级时 reasons 必须为空数组", 0, result.path("reasons").size());
        assertFalse(result.path("capabilities").path("browserUsable").asBoolean());
    }

    @Test
    public void nullHostsNormaliseInsteadOfThrowing() throws Exception {
        ToolInvoker.Capabilities caps = AdapterToolInvoker.capabilitiesOf(null, null);

        assertFalse(caps.browserAvailable());
        assertFalse(caps.browserPoisoned());
        assertFalse(caps.apiAvailable());
        assertTrue("null 宿主按 unavailable 归一后仍是健康断面", health(caps).path("ok").asBoolean());
    }

    @Test
    public void apiOnlyDeploymentKeepsBrowserToolsOutOfTheList() throws Exception {
        JsonNode result = health(AdapterToolInvoker.capabilitiesOf(null, null));

        assertFalse(result.path("capabilities").path("browserUsable").asBoolean());
        assertTrue("能力面字段是脚本接口，缺一个就该红", result.path("capabilities").has("secretFilling"));
        assertTrue(result.path("capabilities").has("apiUsable"));
    }
}