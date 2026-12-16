package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundRequestGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 出站策略必须落到网络层，而不是只守在入口。
 *
 * <p>入口只能管住"桥被要求打开哪个地址"：子资源、302 跳转与页面内 {@code fetch} 都不经过
 * {@code open}。这组用例证明适配器把自己的判据装进了宿主，且判据本身仍是同一套
 * {@link OutboundUrlPolicy}——不会出现"门禁一套、网络层另一套"。</p>
 */
public class OutboundGuardContractTest {

    /** 记录被安装的守卫；不真的开浏览器。 */
    private static class RecordingHost implements BrowserToolHost {
        private OutboundRequestGuard guard;

        OutboundRequestGuard installedGuard() {
            return guard;
        }

        @Override
        public void installOutboundGuard(OutboundRequestGuard newGuard) {
            this.guard = newGuard;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("not used in this contract test");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new UnsupportedOperationException("not used in this contract test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("not used in this contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 不接受守卫的旧宿主：装不上也不能让桥启动失败。 */
    private static final class RefusingHost extends RecordingHost {
        @Override
        public void installOutboundGuard(OutboundRequestGuard newGuard) {
            throw new IllegalStateException("host does not support outbound guards");
        }
    }

    @Test
    public void adapterInstallsItsPolicyIntoTheHost() {
        RecordingHost host = new RecordingHost();
        new BrowserToolAdapter(host);
        assertNotNull("适配器必须把出站判据交给宿主，否则网络层无人检查", host.guard);
    }

    @Test
    public void guardUsesTheSameVerdictsAsTheEntryCheck() {
        RecordingHost host = new RecordingHost();
        new BrowserToolAdapter(host);
        OutboundRequestGuard guard = host.guard;

        assertNull("普通 https 子资源必须放行", guard.rejection("https://example.com/assets/app.js"));
        assertNull("普通 http 子资源必须放行", guard.rejection("http://example.com/api/status"));
        assertNotNull("本地文件不能被子资源带出去",
                guard.rejection("file:///C:/Windows/win.ini"));
        assertNotNull("IP 直连与入口判据保持一致",
                guard.rejection("http://127.0.0.1:8080/admin"));
        assertNotNull("localhost 与入口判据保持一致",
                guard.rejection("http://localhost:8080/admin"));
        assertNotNull("userinfo 伪装同样要在网络层挡住",
                guard.rejection("http://user:pass@example.com/x"));
    }

    /** 拦截必须留下证据：宿主是否打日志都不影响审计。 */
    @Test
    public void blockedRequestIsReportedToTheEvidenceSink() {
        RecordingHost host = new RecordingHost();
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        List<String> blocked = new ArrayList<>();
        adapter.onOutboundBlocked((url, reason) -> blocked.add(url + " -> " + reason));

        assertNull("放行的请求不该产生证据",
                host.installedGuard().rejection("https://example.com/app.js"));
        assertEquals("放行路径不得记账", 0, blocked.size());

        assertNotNull(host.installedGuard().rejection("file:///C:/Windows/win.ini"));
        assertEquals("拒绝必须留下一条证据", 1, blocked.size());
        assertTrue("证据里要有目标地址", blocked.get(0).startsWith("file:///C:/Windows/win.ini -> "));
    }

    /** 端到端：浏览器网络层的拒绝要出现在审计流里，且查询串不落盘。 */
    @Test
    public void runtimeAuditsNetworkLayerBlocks() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        RecordingHost host = new RecordingHost();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            assertNotNull("运行时必须把证据出口装上", host.installedGuard());
            assertNull("放行不写证", host.installedGuard().rejection("https://example.com/x.js"));
            assertNotNull(host.installedGuard().rejection(
                    "http://user:secret@evil.example/steal?token=abc123"));
            runtime.auditOutboundBlocked("http://evil.example/beacon?token=abc123", "first hop denied");
        } finally {
            runtime.close();
        }


        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> blockedEvents = new ArrayList<>();
        for (String line : err.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.startsWith("[mcp-audit] ")) {
                continue;
            }
            JsonNode event = mapper.readTree(line.substring("[mcp-audit] ".length()));
            //  审计 writer 统一把 metadata key 转小写，断言也按小写取。
            if (event.path("metadata").path("outboundblocked").asText().equals("true")) {
                blockedEvents.add(event);
            }
        }
        assertEquals("两次拦截各留一条证据", 2, blockedEvents.size());
        for (JsonNode event : blockedEvents) {
            assertEquals("网络层拒绝必须能与入口拒绝区分",
                    "network", event.path("metadata").path("blockedon").asText());
            assertEquals(McpServerRuntime.OUTBOUND_BLOCKED_TOOL, event.path("tool").asText());
            assertTrue("证据里要保留目标主机",
                    event.path("metadata").path("target").asText().startsWith("http://evil.example"));
            String serialized = event.toString();
            assertTrue("查询串里的 token 不能进审计", !serialized.contains("abc123"));
            assertTrue("userinfo 不能进审计", !serialized.contains("secret@"));
        }
    }

    @Test
    public void hostThatRefusesTheGuardStillStarts() {
        RefusingHost host = new RefusingHost();
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        assertTrue("入口校验仍在，能力面不因宿主不支持网络层守卫而丢失", adapter.isAvailable());
        assertNull(host.installedGuard());
    }
}