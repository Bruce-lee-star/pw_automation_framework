package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.ObservedElement;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.AssertionFailure;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 浏览器工具面的契约测试：不启动浏览器，只验证装配可见性、白名单与参数门禁。
 */
public class BrowserMcpContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void browserToolsAreHiddenWhenHostIsNotConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, BrowserToolAdapter.unavailable());
        List<String> names = names(frame);
        assertEquals(6, names.size());
        assertFalse("未装配宿主时不得列出浏览器工具", names.contains("open_page"));
        assertFalse(names.contains("run_plan"));
        //  文案查询不依赖浏览器：只读文本工具，缺宿主也该可用
        assertTrue(names.contains("nls"));
    }

    @Test
    public void browserToolsAreListedWhenHostIsConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, new BrowserToolAdapter(new NoopHost()));
        List<String> names = names(frame);
        assertTrue(names.contains("open_page"));
        assertTrue(names.contains("snapshot"));
        assertTrue(names.contains("locate_element"));
        assertTrue(names.contains("perform_action"));
        assertFalse("business secret provider is required before exposing credential tools",
                names.contains("fill_configured_password"));
        assertTrue(names.contains("close_page"));
        assertTrue(names.contains("run_plan"));

        JsonNode locate = tool(frame, "locate_element");
        assertEquals("text", locate.at("/inputSchema/required/0").asText());
        assertTrue(locate.at("/inputSchema/properties/roles").isObject());

        JsonNode perform = tool(frame, "perform_action");
        assertEquals(2, perform.at("/inputSchema/required").size());
        assertTrue(perform.at("/inputSchema/properties/value").isObject());

        JsonNode snapshot = tool(frame, "snapshot");
        assertEquals("integer", snapshot.at("/inputSchema/properties/maxElements/type").asText());
        //  默认值与上限是两个数：默认 200 不放宽，显式请求可到 500
        assertEquals(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS,
                snapshot.at("/inputSchema/properties/maxElements/maximum").asInt());
        assertEquals(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS,
                snapshot.at("/inputSchema/properties/maxElements/default").asInt());
        assertEquals(0, snapshot.at("/inputSchema/properties/offset/minimum").asInt());
        assertEquals("role-name",
                snapshot.at("/inputSchema/properties/refFormat/default").asText());
        assertTrue(snapshot.at("/inputSchema/properties/includeOcclusion/default").asBoolean());
    }

    @Test
    public void configuredPasswordToolIsListedOnlyWithBusinessSecretProvider() throws Exception {
        JsonNode frame = call(1, "tools/list", null,
                new BrowserToolAdapter(new NoopHost(), reference -> "test".toCharArray()));
        JsonNode secretTool = tool(frame, "fill_configured_password");
        assertEquals(2, secretTool.at("/inputSchema/required").size());
        assertTrue(secretTool.at("/inputSchema/properties/secretRef").isObject());
        assertFalse(secretTool.at("/inputSchema/properties").has("password"));
    }

    @Test
    public void configuredPasswordIsResolvedOnlyForPasswordFillAndNeverReturned() throws Exception {
        String password = "test-only-secret";
        char[] resolvedSecret = password.toCharArray();
        RecordingHost host = new RecordingHost(snapshotOf("Password"));
        BrowserToolAdapter browser = new BrowserToolAdapter(host, reference -> {
            assertEquals("business-account-alias", reference);
            return resolvedSecret;
        });
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), browser));

        JsonNode frame = call(2, "tools/call", arguments("fill_configured_password",
                MAPPER.createObjectNode().put("secretRef", "business-account-alias")
                        .put("target", "role=textbox;name=Password")), browser);

        JsonNode result = payload(frame);
        assertTrue(result.path("success").asBoolean());
        assertEquals(password, host.lastSecret);
        assertEquals("role=textbox;name=Password", host.lastSecretTarget);
        assertFalse("password must not be returned to the MCP client", frame.toString().contains(password));
        for (char value : resolvedSecret) {
            assertEquals("provider secret buffer must be cleared after use", '\0', value);
        }
    }

    @Test
    public void secretProviderErrorsAreRedactedFromToolResult() throws Exception {
        String secret = "sensitive-decryption-error-detail";
        BrowserToolAdapter browser = new BrowserToolAdapter(new RecordingHost(snapshotOf("Password")),
                reference -> {
                    throw new IllegalStateException(secret);
                });
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), browser));

        JsonNode frame = call(2, "tools/call", arguments("fill_configured_password",
                MAPPER.createObjectNode().put("secretRef", "account-alias")
                        .put("target", "role=textbox;name=Password")), browser);

        assertFalse(frame.toString().contains(secret));
        assertTrue(frame.toString().contains("omitted"));
    }

    @Test
    public void callingBrowserToolWithoutHostFailsClosed() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("open_page", MAPPER.createObjectNode()
                .put("url", "https://example.test")), BrowserToolAdapter.unavailable());
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frame.at("/error/code").asInt());
    }

    @Test
    public void openPageRequiresUrl() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("open_page", MAPPER.createObjectNode()),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("url"));
    }

    @Test
    public void unsupportedActionIsRejectedBeforeTouchingBrowser() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("perform_action",
                        MAPPER.createObjectNode().put("action", "EVAL")
                                .put("target", "role=button;name=Submit")),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("unsupported action"));
    }

    @Test
    public void extraArgumentIsRejectedByWhitelist() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("snapshot",
                        MAPPER.createObjectNode().put("out", "C:/tmp")),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
    }

    @Test
    public void runPlanExposesPerStepFailureDetails() throws Exception {
        String planJson = """
                {"schemaVersion":1,"planId":"detail-plan",
                 "scope":{"url":{"allow":["file:///fixture.html"]}},
                 "steps":[
                  {"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}},
                  {"action":"FILL","target":"role=textbox;name=Account","params":{"value":"top-secret-value"},
                   "scope":{"value":{"allow":["top-secret-value"]}}},
                  {"action":"CLICK","target":"role=button;name=Submit","params":{},"scope":{}}
                ]}
                """;
        StepVerificationResult result = new StepVerificationResult(List.of(
                SnapshotVerificationResult.pass(1),
                new SnapshotVerificationResult(false, List.of(
                        new AssertionFailure("value mismatch", "masked-expected", "***"),
                        new AssertionFailure("element not visible", "visible", "hidden")),
                        2, 0, "digest-step-1"),
                SnapshotVerificationResult.pass(0)));

        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson).put("targetUrl", "file:///fixture.html")),
                new BrowserToolAdapter(new FixedHost(result)));
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);

        assertFalse(payload.path("allPassed").asBoolean());
        assertEquals(1, payload.path("failedStepCount").asInt());
        assertEquals(2, payload.path("failureCount").asInt());
        assertFalse(payload.path("detailsTruncated").asBoolean());

        JsonNode step = payload.at("/failedSteps/0");
        assertEquals(1, step.path("index").asInt());
        assertEquals("FILL", step.path("action").asText());
        assertEquals("role=textbox;name=Account", step.path("target").asText());
        assertEquals(2, step.path("checkedExpectations").asInt());
        assertEquals(0, step.path("passedExpectations").asInt());
        assertEquals(2, step.path("failureCount").asInt());
        assertEquals("digest-step-1", step.path("digest").asText());

        JsonNode firstFailure = payload.at("/failures/0");
        assertEquals(1, firstFailure.path("step").asInt());
        assertEquals("FILL", firstFailure.path("action").asText());
        assertEquals("role=textbox;name=Account", firstFailure.path("target").asText());
        assertEquals("value mismatch", firstFailure.path("message").asText());
        assertEquals("masked-expected", firstFailure.path("expected").asText());
        assertEquals("***", firstFailure.path("actual").asText());

        assertFalse("run_plan 不得回显 FILL 的输入值（可能含口令/账号）",
                payload.toString().contains("top-secret-value"));
    }

    @Test
    public void runPlanDetailListsAreBoundedWhileCountsStayExact() throws Exception {
        List<AssertionFailure> many = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(new AssertionFailure("fail-" + i, "expected-" + i, "actual-" + i));
        }
        StepVerificationResult result = new StepVerificationResult(List.of(
                new SnapshotVerificationResult(false, many, 60, 0)));
        String planJson = """
                {"schemaVersion":1,"planId":"bounded-plan","steps":[
                  {"action":"CLICK","target":"role=button;name=Submit","params":{},"scope":{}}
                ]}
                """;

        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson).put("targetUrl", "file:///fixture.html")),
                new BrowserToolAdapter(new FixedHost(result)));
        JsonNode payload = payload(frame);

        assertEquals(60, payload.path("failureCount").asInt());
        assertEquals(1, payload.path("failedStepCount").asInt());
        assertTrue("被裁剪时必须显式标记", payload.path("detailsTruncated").asBoolean());
        assertEquals(50, payload.path("failures").size());
        assertEquals(1, payload.path("failedSteps").size());
        assertEquals("fail-0", payload.at("/failures/0/message").asText());
    }

    @Test
    public void snapshotKeepsDuplicateRoleNameWithIndexedRefsAndContext() throws Exception {
        Snapshot.ElementState overlayContinue = new Snapshot.ElementState(
                "role=button;name=Continue;nth=1", "button", "Continue",
                true, true, "Continue", 2, "main", List.of(), false, null);
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=Continue", "button", "Continue",
                        true, true, "Continue"),
                new Snapshot.ElementState("role=dialog;name=Confirm", "dialog", "Confirm",
                        true, true, "", 1, "main", List.of(overlayContinue), false, null),
                // 无名称元素不参与重复统计，仍按 role + nth 列出
                new Snapshot.ElementState("role=generic", "generic", "", true, true, ""),
                new Snapshot.ElementState("role=generic;nth=1", "generic", "", true, true, "")));
        List<ObservedElement> observed = List.of(
                new ObservedElement("button", "Continue", "Continue", true, true,
                        List.of(LocatorSpec.role("button", "Continue", 0)), Map.of(), null, true),
                new ObservedElement("button", "Continue", "Continue", true, true,
                        List.of(LocatorSpec.role("button", "Continue", 1)), Map.of(), null, false));
        SnapshotHost host = new SnapshotHost(snapshot, observed, List.of("Pending", "Reference: REF-42"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);

        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(snapshot.elements().size(), host.lastObservedLimit());
        assertEquals("Pending\nReference: REF-42", payload.path("textSummary").asText());
        assertFalse(payload.path("textSummaryTruncated").asBoolean());
        assertTrue(payload.path("textSummaryBytes").asInt() > 0);
        assertEquals(5, payload.path("total").asInt());
        assertEquals(5, payload.path("returned").asInt());
        assertEquals(5, payload.path("elements").size());
        assertFalse(payload.path("truncatedForMcp").asBoolean());

        JsonNode group = payload.at("/duplicateGroups/0");
        assertEquals("button", group.path("role").asText());
        assertEquals("Continue", group.path("name").asText());
        assertEquals(2, group.path("count").asInt());
        assertEquals(2, payload.path("duplicated").asInt());

        JsonNode pageButton = payload.at("/elements/0");
        assertEquals("role=button;name=Continue;nth=0", pageButton.path("ref").asText());
        assertEquals("", pageButton.path("context").asText());
        assertTrue("被遮罩拦住的按钮必须标记 occluded", pageButton.path("occluded").asBoolean());
        JsonNode overlayButton = payload.at("/elements/2");
        assertEquals("role=button;name=Continue;nth=1", overlayButton.path("ref").asText());
        assertEquals("dialog \"Confirm\"", overlayButton.path("context").asText());
        assertFalse("遮罩上的按钮不应标记为被遮挡", overlayButton.path("occluded").asBoolean());
        assertFalse("未提供遮挡判定的元素不得伪造 occluded 字段",
                payload.at("/elements/1").has("occluded"));
    }

    @Test
    public void snapshotIncludesOcclusionObservationByDefault() throws Exception {
        SnapshotHost host = new SnapshotHost(snapshotOf("A"),
                List.of(new ObservedElement("button", "A", "A", true, true,
                        List.of(LocatorSpec.role("button", "A", 0)), Map.of(), null, false)),
                List.of());
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(1, host.lastObservedLimit());
        assertTrue(payload.at("/elements/0").has("occluded"));
        assertFalse(payload.at("/elements/0").path("occluded").asBoolean());
    }

    @Test
    public void snapshotTextSummaryIsByteBoundedAndNeverSplitsCharacter() throws Exception {
        String chinese = "账".repeat(400); // 400 字符 × 3 字节 = 1200 字节
        List<String> lines = List.of(chinese, "下".repeat(400)); // 累计 2400 > 2048
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of());
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot, List.of(), lines));

        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(chinese, payload.path("textSummary").asText());
        assertEquals(1200, payload.path("textSummaryBytes").asInt());
        assertTrue(payload.path("textSummaryTruncated").asBoolean());
    }

    @Test
    public void snapshotPagesWithOffsetAndMaxElements() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A"),
                new Snapshot.ElementState("role=button;name=B", "button", "B", true, true, "B"),
                new Snapshot.ElementState("role=button;name=C", "button", "C", true, true, "C")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        assertEquals(3, first.path("total").asInt());
        assertEquals(0, first.path("offset").asInt());
        assertEquals(1, first.path("returned").asInt());
        assertEquals("A", first.at("/elements/0/name").asText());
        assertTrue("窗口之后仍有元素时必须标记截断", first.path("truncatedForMcp").asBoolean());
        String snapshotId = first.path("snapshotId").asText();
        assertEquals("首页必须给出可回传的分页版本令牌", 16, snapshotId.length());
        assertTrue("首页仍带文本摘要", first.has("textSummary"));

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals("B", second.at("/elements/0/name").asText());
        assertTrue(second.path("truncatedForMcp").asBoolean());
        assertEquals("翻页必须还是同一份页面", snapshotId, second.path("snapshotId").asText());
        assertFalse("后续页不再重发文本摘要", second.has("textSummary"));
        assertFalse("后续页不再重发重复组", second.has("duplicateGroups"));
        List<String> omitted = new ArrayList<>();
        second.path("omitted").forEach(node -> omitted.add(node.asText()));
        assertTrue("省略了哪些固定字段必须显式声明",
                omitted.containsAll(List.of("textSummary", "duplicateGroups")));

        JsonNode last = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", "2").put("maxElements", "5").put("snapshotId", snapshotId));
        assertEquals(2, last.path("offset").asInt());
        assertEquals(1, last.path("returned").asInt());
        assertEquals("C", last.at("/elements/0/name").asText());
        assertFalse("窗口已到末尾不得再报截断", last.path("truncatedForMcp").asBoolean());

        // offset > total：不是错误，就是空窗口，客户端据此停止翻页
        JsonNode beyond = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 10).put("maxElements", 5).put("snapshotId", snapshotId));
        assertEquals(3, beyond.path("total").asInt());
        assertEquals(0, beyond.path("returned").asInt());
        assertEquals(0, beyond.path("elements").size());
        assertFalse(beyond.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void laterPagesDropTheFixedSummaryFields() throws Exception {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            lines.add("line-" + i + "-" + "x".repeat(40));
        }
        Snapshot snapshot = snapshotOf("A", "B", "C", "D", "E");
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot, List.of(), lines));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));

        int firstBytes = first.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int laterBytes = second.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue("后续页省掉固定摘要，单页字节应至少降 40%（首页 " + firstBytes
                + "，后续页 " + laterBytes + "）", laterBytes * 10 <= firstBytes * 6);
    }

    @Test
    public void largeSnapshotPagesAcrossTheDefaultWindow() throws Exception {
        String[] names = new String[250];
        for (int i = 0; i < names.length; i++) {
            names[i] = "E" + i;
        }
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf(names)));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode());
        assertEquals(250, first.path("total").asInt());
        assertEquals(200, first.path("returned").asInt());
        assertTrue(first.path("truncatedForMcp").asBoolean());

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 200).put("snapshotId", first.path("snapshotId").asText()));
        assertEquals(50, second.path("returned").asInt());
        assertEquals("E249", second.at("/elements/49/name").asText());
        assertFalse("最后一页不得再报截断", second.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void offsetWithoutSnapshotIdIsRejected() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue("必须告诉客户端回首页拿令牌",
                frame.at("/error/message").asText().contains("snapshotId"));
    }

    @Test
    public void staleSnapshotIdIsRejectedAfterElementsAreDeleted() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("A", "B", "C", "D"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String staleId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        // 列表头部少了一行：后续页若仍按旧 offset 取，会静默漏掉一个元素
        host.replace(snapshotOf("B", "C", "D"));
        String freshId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();
        assertNotEquals("元素删除必须改变版本", staleId, freshId);

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", staleId)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue("版本不符要明确要求重翻",
                frame.at("/error/message").asText().contains("snapshot changed; restart paging"));
    }

    @Test
    public void staleSnapshotIdIsRejectedAfterElementsAreInserted() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("B", "C", "D"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String staleId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        // 头部插入一行：原来第 1 页末尾的元素会前移，旧 offset 会重复取到它
        host.replace(snapshotOf("A", "B", "C", "D"));
        String freshId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();
        assertNotEquals("元素插入必须改变版本", staleId, freshId);

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", staleId)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("snapshot changed; restart paging"));
    }

    @Test
    public void pagingKeepsServingTheCapturedVersionWhenThePageChangesUnderneath() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));

        host.replace(snapshotOf("X", "A", "B", "C"));
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 2)
                .put("snapshotId", first.path("snapshotId").asText()));

        // 同一版本内翻页：仍是首页看到的那份元素表，不会把新插入的 X 混进来
        assertEquals("B", second.at("/elements/0/name").asText());
        assertEquals("C", second.at("/elements/1/name").asText());
        assertEquals(3, second.path("total").asInt());
    }

    @Test
    public void snapshotRejectsOutOfRangeWindow() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode tooSmall = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("maxElements", 0)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, tooSmall.at("/error/code").asInt());
        assertTrue(tooSmall.at("/error/message").asText().contains("maxElements"));

        JsonNode negative = call(3, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", -1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, negative.at("/error/code").asInt());

        JsonNode notNumber = call(4, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", "first")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, notNumber.at("/error/code").asInt());
    }

    /**
     * 载荷字节预算：5k 元素翻完的总字节 ≤ 500 KB。
     *
     * <p>评审基线是 799,891 B（160 B/元素）。瘦身的收益来自两处：常量默认值（visible /
     * enabled / depth / frame / context）提到页级 {@code defaults} 声明一次、{@code text}
     * 与 {@code name} 相同时不重复传输。</p>
     *
     * <p>fixture 刻意不理想化：混了嵌套容器（非空 context）、text 与 name 不同、
     * 不可见元素——否则这条用例会因为「全是默认值」而虚假通过。</p>
     */
    @Test
    public void fiveThousandElementsStayUnderThePayloadByteBudget() throws Exception {
        int roots = 4285; // 4285 根 + 715 个嵌套子元素 = 5000 个元素
        List<Snapshot.ElementState> tree = new ArrayList<>();
        for (int i = 0; i < roots; i++) {
            String name = "Element " + i;
            boolean visible = i % 10 != 0;
            boolean enabled = i % 20 != 0;
            // 三分之一的元素带可见文本（与 name 不同），六分之一嵌在容器里（context 非空）
            String text = i % 3 == 0 ? name + " label" : name;
            int depth = i % 6 == 0 ? 2 : 1;
            List<Snapshot.ElementState> children = List.of();
            if (i % 6 == 0) {
                children = List.of(new Snapshot.ElementState("role=button;name=Inner " + i,
                        "button", "Inner " + i, true, true, "Inner " + i, 3, "main",
                        List.of(), false, null));
            }
            tree.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    visible, enabled, text, depth, "main", children, false, null));
        }
        Snapshot snapshot = new Snapshot("file:///fixture.html", tree);
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        int bytes = 0;
        int offset = 0;
        String snapshotId = null;
        int pages = 0;
        while (true) {
            var args = MAPPER.createObjectNode().put("offset", offset);
            if (snapshotId != null) {
                args.put("snapshotId", snapshotId);
            }
            JsonNode page = snapshotPayload(adapter, args);
            bytes += page.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            snapshotId = page.path("snapshotId").asText();
            int returned = page.path("returned").asInt();
            offset += returned;
            pages++;
            if (!page.path("truncatedForMcp").asBoolean()) {
                break;
            }
        }

        assertEquals(5000, offset);
        assertEquals(25, pages);
        assertTrue("5k 元素总字节必须 ≤ 500 KB（实测 " + bytes + " B）",
                bytes <= 500 * 1024);
    }

    /** 页级默认值：与默认值相同的字段在元素里省略，客户端按"缺省即默认"还原。 */
    @Test
    public void elementFieldsEqualToThePageDefaultsAreOmitted() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A",
                        1, "main", List.of(), false, null),
                // 文本与名字不同：text 必须保留
                new Snapshot.ElementState("role=button;name=B", "button", "B", true, true, "B label",
                        1, "main", List.of(), false, null),
                // 不可见 / 不可用 / 更深：这些字段与默认值不同，必须保留
                new Snapshot.ElementState("role=button;name=C", "button", "C", false, false, "C",
                        3, "frame-2", List.of(), false, null)));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        JsonNode defaults = payload.path("defaults");
        assertTrue("必须声明页级默认值", defaults.isObject());
        assertTrue(defaults.path("visible").asBoolean());
        assertTrue(defaults.path("enabled").asBoolean());
        assertEquals(1, defaults.path("depth").asInt());
        assertEquals("main", defaults.path("frame").asText());
        assertEquals("", defaults.path("context").asText());
        assertEquals("name", payload.path("textFallback").asText());

        JsonNode first = payload.at("/elements/0");
        assertFalse("与默认值相同的字段必须省略", first.has("visible"));
        assertFalse(first.has("enabled"));
        assertFalse(first.has("depth"));
        assertFalse(first.has("frame"));
        assertFalse(first.has("context"));
        assertFalse("text 与 name 相同就不重复传输", first.has("text"));
        assertEquals("A", first.path("name").asText());

        JsonNode second = payload.at("/elements/1");
        assertEquals("text 与 name 不同时必须保留", "B label", second.path("text").asText());

        JsonNode third = payload.at("/elements/2");
        assertFalse("不可见必须显式声明", third.path("visible").asBoolean());
        assertTrue(third.has("visible"));
        assertTrue(third.has("enabled"));
        assertEquals(3, third.path("depth").asInt());
        assertEquals("frame-2", third.path("frame").asText());
    }

    /**
     * 容器上下文不能被默认值整段吞掉：弹层里的同名元素必须仍带 context。
     *
     * <p>若把 context 取众数，弹层元素多的页面上"在弹层里"这个信息会整段消失，
     * 客户端再也分不出页面按钮与遮罩按钮——这正是快照分页要解决的问题。</p>
     */
    @Test
    public void containerContextSurvivesTheDefaultOmission() throws Exception {
        Snapshot.ElementState overlay = new Snapshot.ElementState(
                "role=button;name=Continue;nth=1", "button", "Continue",
                true, true, "Continue", 2, "main", List.of(), false, null);
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=Continue", "button", "Continue",
                        true, true, "Continue"),
                new Snapshot.ElementState("role=dialog;name=Confirm", "dialog", "Confirm",
                        true, true, "", 1, "main", List.of(overlay), false, null)));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        JsonNode pageButton = payload.at("/elements/0");
        JsonNode overlayButton = payload.at("/elements/2");
        assertEquals("页面按钮的容器上下文为空", "", pageButton.path("context").asText());
        assertTrue("页面按钮的 context 与默认值相同，可省略", !pageButton.has("context"));
        assertEquals("弹层里的按钮必须仍带 dialog 上下文",
                "dialog \"Confirm\"", overlayButton.path("context").asText());
    }

    /**
 * 超大页面必须被硬上限截住，并明确声明"没给全"。
 *
 * <p>评审实测 100k 元素会构建 10 万个 JSON 节点。判据：不超时、不 OOM，
 * 返回 {@code complete=false} 与可执行的分次抓取建议。</p>
 */
    @Test
    public void hugeSnapshotIsCappedAndSaysHowToFetchTheRest() throws Exception {
        int total = 100_000;
        List<Snapshot.ElementState> elements = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            String name = "Element " + i;
            elements.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    true, true, name, 1, "main", List.of(), false, null));
        }
        Snapshot snapshot = new Snapshot("file:///fixture.html", elements);
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        long started = System.currentTimeMillis();
        JsonNode payload = snapshotPayload(adapter, MAPPER.createObjectNode());
        long elapsed = System.currentTimeMillis() - started;

        assertTrue("10 万元素的快照必须在 30 秒内返回（实测 " + elapsed + " ms）", elapsed < 30_000);
        assertFalse("超限快照必须声明不完整", payload.path("complete").asBoolean());
        assertEquals(McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS, payload.path("total").asInt());
        assertEquals(total, payload.path("totalElements").asInt());
        assertTrue(payload.path("cappedByLimit").asBoolean());
        assertEquals(McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS,
                payload.path("elementLimit").asInt());
        assertTrue("必须给出可执行的下一步建议",
                payload.path("suggestion").asText().contains("narrow the scope"));
        assertEquals("重复度口径必须写明只统计保留段", "retained",
                payload.path("duplicatedScope").asText());

        //  触到硬上限后，“翻到保留段的末尾”不等于“读完了”：
        //  还有 totalElements - elementLimit 个元素从未出现，必须继续报截断。
        JsonNode tail = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS - 200)
                .put("maxElements", 200)
                .put("snapshotId", payload.path("snapshotId").asText()));
        assertEquals(200, tail.path("returned").asInt());
        assertTrue("触到上限后即使翻到底也必须继续报截断",
                tail.path("truncatedForMcp").asBoolean());
    }

    /** 翻页命中缓存时不重采；响应必须显式说明这一点（重采 = 又跑了一次全量观测）。 */
    @Test
    public void pagingReportsWhetherThePageWasRecaptured() throws Exception {
        Snapshot snapshot = snapshotOf("A", "B", "C");
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        assertFalse("首页是首次采集，不是重采", first.path("recaptured").asBoolean());
        String snapshotId = first.path("snapshotId").asText();

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertFalse("命中缓存只是切窗口，不得报告重采", second.path("recaptured").asBoolean());
    }

    /**
 * 缓存 TTL 必须与 LLM 往返时间对齐：间隔 60 秒翻页不得触发重采。
 *
 * <p>这是评审点名的失败模式：过期一次不是"再读一遍内存"，而是再调一次全量 observation，
 * 25 页就等于 25 次全量观测，缓存形同虚设。</p>
     */
    @Test
    public void pagingAfterSixtySecondsStillServesTheCachedVersion() throws Exception {
        CountingSnapshotHost host = new CountingSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        long[] now = {1_000_000L};
        adapter.useClock(() -> now[0], 300_000L);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        int snapshotsAfterFirst = host.snapshotCalls();

        // 60 秒后翻页：仍在 5 分钟 TTL 内，必须命中缓存
        now[0] += 60_000L;
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals("B", second.at("/elements/0/name").asText());
        assertEquals("60 秒后翻页不得再采一次快照", snapshotsAfterFirst, host.snapshotCalls());
        assertFalse("命中缓存不得报告重采", second.path("recaptured").asBoolean());
    }

    /** TTL 真过期后必须重采一次，并明确告诉客户端这一页来自新的全量观测。 */
    @Test
    public void pagingAfterTheCacheTtlExpiresRecapturesAndSaysSo() throws Exception {
        CountingSnapshotHost host = new CountingSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        long[] now = {1_000_000L};
        adapter.useClock(() -> now[0], 300_000L);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        int snapshotsAfterFirst = host.snapshotCalls();

        // 超过 5 分钟 TTL：必须重采一次，并明确报告重采
        now[0] += 300_001L;
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals(snapshotsAfterFirst + 1, host.snapshotCalls());
        assertTrue("过期重采必须显式声明", second.path("recaptured").asBoolean());
    }

    /** 默认 ref 形态不变，且分页口径恒在：客户端不必靠字段在不在判断是否被截断。 */
    @Test
    public void snapshotDefaultsToRoleNameRefsAndAlwaysReportsTotals() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode());
        assertEquals("role-name", page.path("refSchema").asText());
        assertEquals("role=button;name=A", page.at("/elements/0/ref").asText());
        //  未超限时两个口径也在，且相等；截断标志为 false 而不是缺席
        assertTrue("cappedByLimit 必须恒在", page.has("cappedByLimit"));
        assertFalse(page.path("cappedByLimit").asBoolean());
        assertTrue("totalElements 必须恒在", page.has("totalElements"));
        assertEquals(page.path("total").asInt(), page.path("totalElements").asInt());
        assertFalse("未超限不得出现 suggestion", page.has("suggestion"));
    }

    /** 默认值与上限拆开后：显式请求可越过默认 200，但越不过 500 的契约上限。 */
    @Test
    public void explicitWindowMayExceedTheDefaultButNotTheCeiling() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("maxElements", McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS));
        assertEquals(2, page.path("returned").asInt());

        JsonNode rejected = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("maxElements", McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS + 1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, rejected.at("/error/code").asInt());
        assertTrue(rejected.at("/error/message").asText()
                .contains(String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS)));
    }

    /** index-v1：ref 变短，但 perform_action 仍要落到同一个真定位符上（双读的正面用例）。 */
    @Test
    public void indexRefsAreShortAndResolveToTheSameLocator() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A", "B"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode().put("refFormat", "index"));
        assertEquals("index-v1", page.path("refSchema").asText());
        assertEquals("e0", page.at("/elements/0/ref").asText());
        assertEquals("e1", page.at("/elements/1/ref").asText());

        JsonNode acted = payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e1")), adapter));
        assertEquals("role=button;name=B", acted.path("locator").asText());
        assertEquals("role=button;name=B", host.lastCommand().targetRef());
    }

    @Test
    public void snapshotAnnotatesOnlyUniquelyMappedNlsKeys() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("page-nls-snapshot");
        dir.toFile().deleteOnExit();
        java.nio.file.Path bundle = dir.resolve("NLS_fixture.json");
        java.nio.file.Files.writeString(bundle, """
                {"en-US": {"key_a": "A", "key_b": "B", "dup_one": "C", "dup_two": "C"}}
                """, java.nio.charset.StandardCharsets.UTF_8);
        bundle.toFile().deleteOnExit();
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");
        try {
            BrowserToolAdapter adapter = new BrowserToolAdapter(
                    new MutableSnapshotHost(snapshotOf("A", "B", "C")));
            payload(call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

            JsonNode page = snapshotPayload(adapter,
                    MAPPER.createObjectNode().put("nlsKeys", true));
            assertTrue(page.path("nlsKeys").asBoolean());
            assertEquals("key_a", page.at("/elements/0/nls").asText());
            assertEquals("key_b", page.at("/elements/1/nls").asText());
            //  C 被两个 key 争用：宁可不标，也不能让生成脚本断言到另一个功能的文案
            assertFalse(page.at("/elements/2").has("nls"));

            //  未请求时一律不标，载荷与旧行为逐字节一致
            BrowserToolAdapter plain = new BrowserToolAdapter(
                    new MutableSnapshotHost(snapshotOf("A")));
            payload(call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), plain));
            assertFalse(snapshotPayload(plain, MAPPER.createObjectNode())
                    .at("/elements/0").has("nls"));
        } finally {
            PageNls.reset();
            System.clearProperty(PageNls.DIR_PROPERTY);
        }
    }

    /** 翻页改 nlsKeys 会让两页的"有没有 key"口径不一致，必须要求重翻。 */
    @Test
    public void nlsKeysFlagCannotChangeWithinOneSnapshot() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(
                new MutableSnapshotHost(snapshotOf("A", "B", "C")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String snapshotId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", snapshotId)
                .put("nlsKeys", true)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("nlsKeys cannot change"));
    }

    /** 双读的负面用例：role-name 快照下收到 eN 必须报错，且错误说明怎么改，而不是猜一个元素。 */
    @Test
    public void indexRefOnRoleNameSnapshotIsRejectedWithAnActionableError() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        snapshotPayload(adapter, MAPPER.createObjectNode());

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e0")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        String message = frame.at("/error/message").asText();
        assertTrue(message, message.contains("index ref"));
        assertTrue("错误必须给出开启方式: " + message, message.contains("refFormat=index"));
        assertNull("不得退化成猜测定位", host.lastCommand());
    }

    /** 索引越界与翻页改形态都必须失败：这两种情况继续执行都会落到错误元素上。 */
    @Test
    public void indexRefOutOfRangeAndFormatSwitchAreRejected() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A", "B"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("refFormat", "index").put("maxElements", 1));
        String snapshotId = page.path("snapshotId").asText();

        JsonNode outOfRange = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e9")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, outOfRange.at("/error/code").asInt());
        assertTrue(outOfRange.at("/error/message").asText().contains("out of range"));
        assertNull(host.lastCommand());

        JsonNode switched = call(3, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, switched.at("/error/code").asInt());
        assertTrue(switched.at("/error/message").asText().contains("refFormat cannot change"));
    }

    /** 记录最后一次执行的命令：用来证明 ref 解析落到的是<b>哪个</b>元素，而不是"成功执行了"。 */
    private static final class RecordingHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private Command lastCommand;
        private String lastSecret;
        private String lastSecretTarget;

        RecordingHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        Command lastCommand() {
            return lastCommand;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return snapshot;
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    lastCommand = command;
                    return CommandResult.ok(snapshot);
                }

                @Override
                public CommandResult fillSecret(LocatorSpec target, java.util.function.Supplier<char[]> secretSupplier) {
                    char[] secret = secretSupplier.get();
                    lastSecretTarget = target.canonical();
                    try {
                        lastSecret = new String(secret);
                    } finally {
                        java.util.Arrays.fill(secret, '\0');
                    }
                    return CommandResult.ok(snapshot);
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 统计快照采集次数的宿主：重采是"又跑了一次全量观测"，必须能被观测到。 */
    private static final class CountingSnapshotHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private int snapshotCalls;

        CountingSnapshotHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        int snapshotCalls() {
            return snapshotCalls;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    snapshotCalls++;
                    return snapshot;
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    throw new UnsupportedOperationException("no browser in contract test");
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static Snapshot snapshotOf(String... names) {
        List<Snapshot.ElementState> elements = new ArrayList<>();
        for (String name : names) {
            elements.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    true, true, name));
        }
        return new Snapshot("file:///fixture.html", elements);
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue("工具结果必须是单帧 JSON 文本: " + frame, text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    private static JsonNode snapshotPayload(BrowserToolAdapter adapter, JsonNode args) throws Exception {
        return payload(call(2, "tools/call", arguments("snapshot", args), adapter));
    }

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser) throws Exception {
        var request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());
        assertNotNull(frame);
        return frame;
    }

    private static JsonNode arguments(String name, JsonNode args) {
        var params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        return params;
    }

    private static List<String> names(JsonNode frame) {
        List<String> names = new ArrayList<>();
        frame.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    private static JsonNode tool(JsonNode frame, String name) {
        for (JsonNode tool : frame.at("/result/tools")) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        throw new AssertionError("tool not found: " + name);
    }

    /** 快照可在测试中途替换，模拟列表插入/删除导致的 DOM 漂移。 */
    private static final class MutableSnapshotHost implements BrowserToolHost {
        private volatile Snapshot snapshot;
        private final List<String> textLines;

        MutableSnapshotHost(Snapshot snapshot) {
            this(snapshot, List.of());
        }

        MutableSnapshotHost(Snapshot snapshot, List<String> textLines) {
            this.snapshot = snapshot;
            this.textLines = textLines;
        }

        void replace(Snapshot next) {
            this.snapshot = next;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new MutableChannel(this, textLines);
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static final class MutableChannel implements BrowserCommandChannel {
        private final MutableSnapshotHost host;
        private final List<String> textLines;

        MutableChannel(MutableSnapshotHost host, List<String> textLines) {
            this.host = host;
            this.textLines = textLines;
        }

        @Override
        public Snapshot snapshot() {
            return host.snapshot;
        }

        @Override
        public List<String> ariaTextLines() {
            return textLines;
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }
    }

    /** 只验证装配与参数门禁：任何浏览器调用都会显式失败，防止测试误触真实浏览器。 */
    private static final class NoopHost implements BrowserToolHost {
        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 返回固定验证结果，用于确定性校验 run_plan 响应构造（不触达浏览器）。 */
    private static final class FixedHost implements BrowserToolHost {
        private final StepVerificationResult result;

        FixedHost(StepVerificationResult result) {
            this.result = result;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            return result;
        }

        @Override
        public void closeAll() {
        }
    }

    /** 返回固定快照 / 观测 / 文本行，确定性校验 snapshot 展示规则（不触达浏览器）。 */
    private static final class SnapshotHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private final List<ObservedElement> observed;
        private final List<String> textLines;
        private int lastObservedLimit = -1;

        SnapshotHost(Snapshot snapshot) {
            this(snapshot, List.of(), List.of());
        }

        SnapshotHost(Snapshot snapshot, List<ObservedElement> observed, List<String> textLines) {
            this.snapshot = snapshot;
            this.observed = observed;
            this.textLines = textLines;
        }

        int lastObservedLimit() {
            return lastObservedLimit;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new SnapshotChannel(snapshot, textLines);
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return new PageObservationProvider() {
                @Override
                public PageObservation observe(String url) {
                    return new PageObservation(url, url, observed, "stub");
                }

                @Override
                public PageObservation observe(String url, int maxElements) {
                    lastObservedLimit = maxElements;
                    return new PageObservation(url, url,
                            observed.subList(0, Math.min(observed.size(), maxElements)), "stub");
                }
            };
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static final class SnapshotChannel implements BrowserCommandChannel {
        private final Snapshot snapshot;
        private final List<String> textLines;

        SnapshotChannel(Snapshot snapshot, List<String> textLines) {
            this.snapshot = snapshot;
            this.textLines = textLines;
        }

        @Override
        public Snapshot snapshot() {
            return snapshot;
        }

        @Override
        public List<String> ariaTextLines() {
            return textLines;
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }
    }
}
