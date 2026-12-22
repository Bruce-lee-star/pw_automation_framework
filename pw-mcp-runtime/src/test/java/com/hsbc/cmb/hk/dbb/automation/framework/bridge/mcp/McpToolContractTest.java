package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.RecordedSkeleton;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.RecordedStep;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.SkeletonPromptBundle;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.llm.LlmGateway;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * T13 端到端契约：prompt / check 共用 CLI 的确定性门禁，check 直接回传可采信 StepPlan，
 * impact 不暴露、白名单不由 client 注入、桥 classpath 上仍无 LLM 实现。
 */
public class McpToolContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PAGE_REF = "https://www.example.com/logon";

    private String previousOrigins;

    @Before
    public void configureApprovedOriginsOnServer() {
        previousOrigins = System.getProperty(McpConfig.ORIGINS_PROPERTY);
        System.setProperty(McpConfig.ORIGINS_PROPERTY, "codegen");
    }

    @After
    public void restoreOrigins() {
        if (previousOrigins == null) {
            System.clearProperty(McpConfig.ORIGINS_PROPERTY);
        } else {
            System.setProperty(McpConfig.ORIGINS_PROPERTY, previousOrigins);
        }
    }

    @Test
    public void promptReturnsCliRedactedBundleVerbatim() throws Exception {
        String skeleton = twoStepSkeleton();

        JsonNode frame = call("prompt", args(skeleton, null));

        assertFalse("prompt 不应产生 RPC error: " + frame, frame.has("error"));
        assertFalse(frame.at("/result/isError").asBoolean(true));
        String text = contentText(frame);
        assertEquals("必须与 CLI 同源，不得另写一套提示词",
                SkeletonPromptBundle.of(RecordedSkeleton.parse(skeleton), true).trim(), text.trim());
        assertTrue("值必须占位化", text.contains("${value}"));
        assertFalse("业务值不得出域", text.contains("alice"));
    }

    @Test
    public void checkReturnsTrustworthyStepPlanInTheSameSession() throws Exception {
        String suggestion = "好的，结果如下：\n```json\n" + clickPlan() + "\n```\n";

        JsonNode frame = call("check", args(singleClickSkeleton(), suggestion));

        assertFalse("门禁通过时 isError 必须为 false: " + frame,
                frame.at("/result/isError").asBoolean(true));
        JsonNode payload = MAPPER.readTree(contentText(frame));
        assertTrue(payload.get("ok").asBoolean());
        JsonNode plan = payload.get("plan");
        assertNotNull("验收要求：一次会话直接拿到 StepPlan，不再手工复制", plan);
        assertEquals("plan-from-copilot", plan.get("planId").asText());
        assertEquals("role=button;name=Submit", plan.at("/steps/0/target").asText());
        assertNotNull("回传的 plan 必须能被 StepPlan.parse（路径 C 可直接消费）",
                StepPlan.parse(plan.toString()));
    }

    @Test
    public void checkIgnoresDecoyJsonBeforeThePlan() throws Exception {
        // 助手先给一个"反面示例"再给正确计划：回传的 plan 必须是被 check 接受的那一段
        String decoy = "{\"schemaVersion\":1,\"planId\":\"plan-decoy\","
                + "\"steps\":[{\"action\":\"EVAL\",\"target\":\"role=button;name=Submit\"}]}";
        String suggestion = "先看这个错误示例（不要照抄）：\n```json\n" + decoy
                + "\n```\n正确结果：\n```json\n" + clickPlan() + "\n```";

        JsonNode frame = call("check", args(singleClickSkeleton(), suggestion));

        assertFalse("门禁通过时 isError 必须为 false: " + frame,
                frame.at("/result/isError").asBoolean(true));
        JsonNode plan = MAPPER.readTree(contentText(frame)).get("plan");
        assertNotNull("必须回传计划", plan);
        assertEquals("plan-from-copilot", plan.get("planId").asText());
    }

    @Test
    public void divergentSuggestionIsAToolErrorWithoutPlan() throws Exception {
        String bad = clickPlan().replace("name=Submit", "name=Go");

        JsonNode frame = call("check", args(singleClickSkeleton(), bad));

        assertFalse("退出码 1 是正常 tool result，不是协议错误", frame.has("error"));
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = MAPPER.readTree(contentText(frame));
        assertFalse(payload.get("ok").asBoolean());
        assertTrue("被拒时不得回传计划", payload.get("plan").isNull());
        assertTrue(payload.get("summary").asText().contains("equivalent=false"));
    }

    @Test
    public void checkFailsClosedWithoutServerConfiguredOrigins() throws Exception {
        System.clearProperty(McpConfig.ORIGINS_PROPERTY);
        Assume.assumeTrue("测试环境不应预置该环境变量",
                System.getenv(McpConfig.ORIGINS_ENV) == null);

        JsonNode frame = call("check", args(singleClickSkeleton(), clickPlan()));

        assertEquals("服务端配置缺失不是客户端参数错误", McpProtocol.INTERNAL_ERROR,
                frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("approved origins"));
        assertTrue(frame.at("/error/data/reason").asText().contains("approved origins"));
        assertTrue(frame.at("/error/data/remediation").asText().contains("doctor"));
    }

    @Test
    public void impactIsNotCallableOverTheProtocol() throws Exception {
        JsonNode frame = call("impact", args(singleClickSkeleton(), null));

        assertEquals("tools/call 方法存在，缺的是工具名：按 MCP 语义回 Invalid Params",
                McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("not exposed"));
    }

    @Test
    public void clientCannotInjectOriginsOrPathArguments() throws Exception {
        for (String forbidden : List.of("origins", "sources", "out", "features", "keepValues")) {
            ObjectNode arguments = MAPPER.createObjectNode();
            arguments.put("skeletonJson", singleClickSkeleton());
            arguments.put(forbidden, "anything");
            JsonNode frame = call("check", arguments.toString());
            assertEquals("字段 " + forbidden + " 必须被服务端拒绝",
                    McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        }
    }

    @Test
    public void blankOrOversizedArgumentsAreRejectedWithoutCrashing() throws Exception {
        assertEquals(McpProtocol.INVALID_PARAMS,
                call("prompt", args("   ", null)).at("/error/code").asInt());
        String oversized = "x".repeat(SkeletonToolAdapter.MAX_INPUT_CHARS + 1);
        assertEquals(McpProtocol.INVALID_PARAMS,
                call("prompt", args(oversized, null)).at("/error/code").asInt());
        assertEquals(McpProtocol.INVALID_PARAMS,
                call("check", args(singleClickSkeleton(), "")).at("/error/code").asInt());
    }

    @Test
    public void noProductionLlmGatewayRegistrationAndNoBridgeDependency() throws Exception {
        //  层次说明：MCP 运行时模块的测试 classpath 不应带分析层测试桩；这里只验证生产装配面
        //  没有 LlmGateway SPI，也不会在桥的公开签名里暴露它。
        String resource = "META-INF/services/" + LlmGateway.class.getName();
        Enumeration<URL> urls = McpToolContractTest.class.getClassLoader().getResources(resource);
        List<String> production = new ArrayList<>();
        while (urls.hasMoreElements()) {
            production.add(urls.nextElement().toExternalForm());
        }
        assertTrue("main 产物不得注册 LlmGateway（生产 resolveOrNull() 须为 null）: " + production,
                production.isEmpty());

        for (Class<?> bridge : List.of(McpStdioServer.class, McpProtocol.class,
                SkeletonToolAdapter.class, McpToolCatalog.class, McpConfig.class)) {
            for (Method m : bridge.getDeclaredMethods()) {
                assertFalse("桥不得返回 LlmGateway: " + bridge.getSimpleName() + "." + m.getName(),
                        m.getReturnType() == LlmGateway.class);
                for (Class<?> parameter : m.getParameterTypes()) {
                    assertFalse("桥不得接收 LlmGateway: " + m.getName(),
                            parameter == LlmGateway.class);
                }
            }
        }
    }

    @Test
    public void temporarySkeletonFilesAreCleanedUp() throws Exception {
        call("prompt", args(singleClickSkeleton(), null));

        try (Stream<Path> tmp = Files.list(Paths.get(System.getProperty("java.io.tmpdir")))) {
            assertFalse("临时骨架文件必须即用即删",
                    tmp.anyMatch(p -> p.getFileName().toString().startsWith("pw-mcp-skeleton-")));
        }
    }

    @Test
    public void analyzeRequirementReturnsMenuPathAndTestData() throws Exception {
        String requirement = "Feature: 跨行转账\n"
                + "URL: https://example.test/app\n"
                + "菜单: Payments > Transfers\n"
                + "数据: username=alice, amount=100\n"
                + "Scenario: 提交转账\nWhen 填写表单\nThen 显示成功";
        JsonNode frame = call("analyze_requirement",
                MAPPER.createObjectNode().put("requirementText", requirement).toString());

        assertFalse(frame.at("/result/isError").asBoolean());
        JsonNode payload = MAPPER.readTree(contentText(frame));
        assertEquals("https://example.test/app", payload.at("/pageRef").asText());
        assertEquals(2, payload.at("/menuLabels").size());
        assertEquals("Transfers", payload.at("/menuLabels/1").asText());
        assertEquals("alice", payload.at("/testData/username").asText());
    }

    @Test
    public void planRequirementReturnsPlanConsumableByVerify() throws Exception {
        String requirement = "URL: https://example.test/app\n菜单: Payments > Transfers\n数据: username=alice";
        JsonNode planFrame = call("plan_requirement",
                MAPPER.createObjectNode().put("requirementText", requirement).toString());
        assertFalse(planFrame.at("/result/isError").asBoolean());
        String planJson = contentText(planFrame);
        StepPlan plan = StepPlan.parse(planJson);
        assertEquals(List.of(Command.ActionType.NAVIGATE, Command.ActionType.CLICK,
                        Command.ActionType.CLICK, Command.ActionType.FILL,
                        Command.ActionType.ASSERT_VISIBLE),
                plan.steps().stream().map(Command::action).toList());

        JsonNode verifyFrame = call("verify_plan",
                MAPPER.createObjectNode().put("planJson", planJson).toString());
        assertFalse(verifyFrame.at("/result/isError").asBoolean());
        JsonNode verification = MAPPER.readTree(contentText(verifyFrame));
        assertTrue(verification.at("/ok").asBoolean());
        assertEquals(plan.steps().size(), verification.at("/steps").asInt());
    }

    @Test
    public void planExtractionRejectsJsonThatFailsStepPlanValidation() {
        String suggestion = "```json\n{\"steps\":\"not-a-plan\"}\n```";

        try {
            SkeletonToolAdapter.extractPlan(suggestion);
            fail("不能把“长得像计划”的 JSON 当成合法计划交给调用方");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("no valid StepPlan"));
        }
    }

    @Test
    public void verifyPlanRejectsUnknownAction() throws Exception {
        String badPlan = "{\"schemaVersion\":1,\"planId\":\"bad\","
                + "\"steps\":[{\"action\":\"RUN_CODE\",\"params\":{}}]}";
        JsonNode frame = call("verify_plan",
                MAPPER.createObjectNode().put("planJson", badPlan).toString());

        assertTrue(frame.at("/result/isError").asBoolean());
    }

    @Test
    public void blankRequirementTextIsInvalidParamsForAnalyze() throws Exception {
        JsonNode frame = call("analyze_requirement",
                MAPPER.createObjectNode().put("requirementText", "   ").toString());

        assertEquals("空白需求文本是客户端参数错误", McpProtocol.INVALID_PARAMS,
                frame.at("/error/code").asInt());
        assertFalse("参数错误不得回工具结果: " + frame, frame.has("result"));
    }

    @Test
    public void oversizedRequirementTextIsInvalidParamsForPlan() throws Exception {
        String oversized = "x".repeat(SkeletonToolAdapter.MAX_INPUT_CHARS + 1);
        JsonNode frame = call("plan_requirement",
                MAPPER.createObjectNode().put("requirementText", oversized).toString());

        assertEquals("超长需求文本是客户端参数错误", McpProtocol.INVALID_PARAMS,
                frame.at("/error/code").asInt());
        assertFalse("参数错误不得回工具结果: " + frame, frame.has("result"));
    }

    @Test
    public void blankPlanJsonIsInvalidParams() throws Exception {
        JsonNode frame = call("verify_plan",
                MAPPER.createObjectNode().put("planJson", "  ").toString());

        assertEquals("空白计划是客户端参数错误", McpProtocol.INVALID_PARAMS,
                frame.at("/error/code").asInt());
        assertFalse("参数错误不得回工具结果: " + frame, frame.has("result"));
    }

    @Test
    public void listedToolsShareOneSchemaAndValidationContract() {
        JsonNode tools = McpToolCatalog.tools(true, true, true);
        assertTrue("tools/list 不能为空", tools.size() > 0);
        Set<String> seen = new HashSet<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText();
            assertTrue("工具名不得重复: " + name, seen.add(name));
            JsonNode schema = tool.path("inputSchema");
            assertEquals("inputSchema 必须禁止未声明字段: " + name,
                    false, schema.path("additionalProperties").asBoolean(true));
            assertEquals("运行时 schema 必须与 tools/list 同源: " + name,
                    schema, McpToolCatalog.toolSchema(name));
            assertEquals("required 必须与运行时必填一致: " + name,
                    McpToolCatalog.requiredArguments(name), names(schema.path("required")));
            assertEquals("properties 必须与允许字段一致: " + name,
                    McpToolCatalog.allowedArguments(name), names(schema.path("properties").fieldNames()));
        }
    }

    @Test
    public void everyListedToolRejectsArgumentsOutsideItsSchema() throws Exception {
        for (JsonNode tool : McpToolCatalog.tools(true, true, true)) {
            String name = tool.path("name").asText();
            ObjectNode arguments = MAPPER.createObjectNode().put("__contract_probe__", "x");
            assertInvalid(name, arguments, "unsupported argument", "__contract_probe__");
        }
    }

    @Test
    public void runtimeValidationMatchesSchemaRules() throws Exception {
        assertInvalid("prompt", MAPPER.createObjectNode(), "skeletonJson", "required");
        assertInvalid("prompt", MAPPER.createObjectNode().put("skeletonJson", 7), "must be a string");
        assertInvalid("locate_element", MAPPER.createObjectNode()
                .put("by", "id").put("selector", "x"), "'by' must be one of");
        assertInvalid("nls", MAPPER.createObjectNode()
                .put("op", "lookup").put("limit", 0), "must be >= 1");
        assertInvalid("nls", MAPPER.createObjectNode()
                .put("op", "list").put("limit", "1.9"), "must be an integer");
        assertInvalid("nls", MAPPER.createObjectNode()
                .put("op", "list").put("limit", "NaN"), "must be an integer");
        assertInvalid("nls", MAPPER.createObjectNode()
                .put("op", "list").put("limit", "100000000000"), "must be <= 100");
        assertInvalid("nls", MAPPER.createObjectNode()
                .put("op", "list").put("limit", "maybe"), "must be an integer");
        assertInvalid("fill_configured_password", MAPPER.createObjectNode()
                .put("secretRef", "../outside").put("target", "role=textbox;name=Password"),
                "invalid format");
    }

    @Test
    public void schemaConformingArgumentsStillReachTheTool() throws Exception {
        JsonNode frame = call("prompt", args(singleClickSkeleton(), null));

        assertFalse("合法参数不得被 schema 门禁拦下: " + frame, frame.has("error"));
        assertFalse(frame.at("/result/isError").asBoolean(true));
    }

    @Test
    public void numericStringAndJsonNumberTakeTheSamePath() throws Exception {
        JsonNode fromString = call("nls", "{\"op\":\"list\",\"limit\":\"2\"}");
        JsonNode fromNumber = call("nls", "{\"op\":\"list\",\"limit\":2}");

        assertFalse("数字字符串不得被 schema 门禁当作非法类型: " + fromString,
                fromString.has("error"));
        assertFalse(fromString.at("/result/isError").asBoolean(true));
        assertEquals("同一数值的两种写法必须走到同一工具结果",
                fromNumber.at("/result/content/0/text"), fromString.at("/result/content/0/text"));
    }

    @Test
    public void numericLiteralsUseStrictJsonIntegerForms() throws Exception {
        for (String literal : new String[] {"0x1p3", "1d", "+1", "1e2", "1.5", "1.0"}) {
            assertInvalid("nls", MAPPER.createObjectNode()
                    .put("op", "list").put("limit", literal), "must be an integer");
        }
        JsonNode integer = call("nls", "{\"op\":\"list\",\"limit\":1}");
        assertFalse("JSON 整数字面量必须照常通过: " + integer, integer.has("error"));
    }

    @Test
    public void booleanArgumentsRejectStringScalarsAtSchemaGate() throws Exception {
        ObjectNode arguments = MAPPER.createObjectNode()
                .put("action", "CLICK").put("includeSnapshot", "true");
        assertInvalid("perform_action", arguments, "must be a boolean");
    }

    @Test
    public void enumCandidatesNormalizeBySchemaType() throws Exception {
        assertEquals("整数枚举候选 1.0 与 1 归一为同一标量",
                "1", McpProtocol.normalizeEnumCandidate(MAPPER.readTree("1.0"), "integer"));
        assertEquals("指数写法按数值归一",
                "100", McpProtocol.normalizeEnumCandidate(MAPPER.readTree("1e2"), "number"));
        assertFalse("数字不得冒充字符串枚举",
                "1".equals(McpProtocol.normalizeEnumCandidate(MAPPER.readTree("1"), "string")));
    }

    @Test
    public void integerHelperRejectsOutOfRangeInsteadOfDefaulting() throws Exception {
        try {
            McpProtocol.integer(MAPPER.readTree("2147483648"), "limit");
            fail("越界整数必须报错，不能静默回退到默认值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("limit"));
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static JsonNode call(String tool, String argumentsJson) throws Exception {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", tool);
        params.set("arguments", MAPPER.readTree(argumentsJson));
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", "tc");
        request.put("method", "tools/call");
        request.set("params", params);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream diagnostics = new PrintStream(err, true, StandardCharsets.UTF_8);
        McpStdioServer.run(
                new ByteArrayInputStream((request + "\n").getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                diagnostics,
                new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals("一次 tools/call 必须恰好回一帧: " + out.toString(StandardCharsets.UTF_8),
                1, frames.size());
        return frames.get(0);
    }

    private static String args(String skeletonJson, String suggestionText) {
        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.put("skeletonJson", skeletonJson);
        if (suggestionText != null) {
            arguments.put("suggestionText", suggestionText);
        }
        return arguments.toString();
    }

    private static String contentText(JsonNode frame) {
        return frame.at("/result/content/0/text").asText();
    }

    private static void assertInvalid(String tool, ObjectNode arguments, String... messageParts)
            throws Exception {
        JsonNode frame = call(tool, arguments.toString());
        assertEquals("参数错误必须是 Invalid Params: " + tool + " " + arguments,
                McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        String message = frame.at("/error/message").asText();
        for (String part : messageParts) {
            assertTrue("错误信息需可操作: " + message, message.contains(part));
        }
        assertFalse("参数错误不得回工具结果: " + frame, frame.has("result"));
    }

    private static Set<String> names(JsonNode array) {
        Set<String> result = new HashSet<>();
        for (JsonNode item : array) {
            result.add(item.asText());
        }
        return result;
    }

    private static Set<String> names(Iterator<String> fields) {
        Set<String> result = new HashSet<>();
        fields.forEachRemaining(result::add);
        return result;
    }

    private static String singleClickSkeleton() {
        return new RecordedSkeleton(RecordedSkeleton.SUPPORTED_SCHEMA_VERSION, "codegen", PAGE_REF,
                List.of(new RecordedStep("CLICK", "role=button;name=Submit", Map.of()))).toJson();
    }

    private static String twoStepSkeleton() {
        return new RecordedSkeleton(RecordedSkeleton.SUPPORTED_SCHEMA_VERSION, "codegen", PAGE_REF,
                List.of(RecordedStep.of("NAVIGATE", null, "url", PAGE_REF),
                        new RecordedStep("FILL", "role=textbox;name=User", Map.of("value", "alice"))))
                .toJson();
    }

    /** 与 RuleBasedIntentTranslator 的基线同构：plan 级 url 取值域 + 单 CLICK。 */
    private static String clickPlan() {
        return "{\"schemaVersion\":1,\"planId\":\"plan-from-copilot\","
                + "\"scope\":{\"url\":{\"allow\":[\"" + PAGE_REF + "\"]}},"
                + "\"steps\":[{\"action\":\"CLICK\",\"target\":\"role=button;name=Submit\"}]}";
    }
}
