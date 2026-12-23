package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 暴露面策略的契约测试：内置基线、外部覆盖、以及四类断言各自会失败。 */
public class McpExposurePolicyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void builtInBaselineAcceptsTheRealCatalog() {
        ArrayNode tools = McpToolCatalog.tools(true, true, true);

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertFalse(report.hasError());
        //  注解里的 8 个只读工具中，list_webmcp_tools 归入"不可信输入"组，单独计数；
        //  nls op=reload 会替换进程内文案表，不得再算只读。
        assertEquals("只读集合必须逐项匹配目录语义，而不是只比数量",
                Set.of(McpToolCatalog.PROMPT, McpToolCatalog.ANALYZE_REQUIREMENT,
                        McpToolCatalog.PLAN_REQUIREMENT, McpToolCatalog.VERIFY_PLAN,
                        McpToolCatalog.SNAPSHOT, McpToolCatalog.LOCATE_ELEMENT,
                        McpToolCatalog.PAGE_DIAGNOSTICS),
                new HashSet<>(report.readOnly()));
        assertFalse(report.readOnly().contains(McpToolCatalog.NLS));
        assertEquals("不可信输入只允许两个固定身份",
                Set.of(McpToolCatalog.LIST_WEBMCP_TOOLS, McpToolCatalog.CALL_WEBMCP_TOOL),
                new HashSet<>(report.untrusted()));
        assertEquals("clean run 不产生问题行", 0, report.findings().size());
        assertEquals(McpDoctor.Level.OK, report.highest());
    }

    @Test
    public void forbiddenToolIsAnError() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.IMPACT, true));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertTrue(report.hasError());
        assertEquals(McpDoctor.Level.ERROR, report.highest());
        assertTrue(report.findings().get(0).message().contains("forbidden tool is exposed: impact"));
    }

    @Test
    public void filesystemShapedParameterIsAnError() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.PROMPT, true, "skeletonJson", "filePath"));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertTrue(report.hasError());
        assertTrue(report.findings().stream()
                .anyMatch(finding -> finding.message().contains("filesystem-shaped parameter 'filePath'")));
    }

    @Test
    public void profileParametersAreNotFilesystemShaped() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.PROMPT, true, "profile", "envProfile"));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertFalse("profile/envProfile 只是配置档名，不应被 file 子串误判", report.hasError());
        assertTrue("合法参数不应产生任何 findings", report.findings().isEmpty());
    }

    @Test
    public void fileRootsMatchCamelCaseAndSnakeCaseForms() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.PROMPT, true,
                "fileName", "configFile", "sourceFiles", "target_dir"));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertEquals(4, report.findings().stream()
                .filter(finding -> finding.message().contains("filesystem-shaped parameter"))
                .count());
    }

    @Test
    public void unknownToolWarnsUntilTheOverrideListsIt() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.PROMPT, true));
        tools.add(tool("notes", true));

        McpExposurePolicy.Report reported =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());
        assertEquals(McpDoctor.Level.WARN, reported.highest());
        assertTrue(reported.findings().stream()
                .anyMatch(finding -> finding.message().contains("not in the built-in baseline: notes")));

        McpExposurePolicy.Policy allowNotes = new McpExposurePolicy.Policy(
                Set.of("notes"), Set.of(), Set.of(), Set.of(), null);
        McpExposurePolicy.Report accepted = McpExposurePolicy.evaluate(tools, allowNotes);
        assertFalse(accepted.hasError());
        assertEquals(McpDoctor.Level.OK, accepted.highest());
    }

    @Test
    public void overrideCanDenyAToolThatTheBaselineAllows() {
        ArrayNode tools = McpToolCatalog.tools(true, false, true);
        McpExposurePolicy.Policy denyApi = new McpExposurePolicy.Policy(
                Set.of(), Set.of(McpToolCatalog.CALL_API), Set.of(), Set.of(), null);

        McpExposurePolicy.Report report = McpExposurePolicy.evaluate(tools, denyApi);

        assertTrue(report.hasError());
        assertTrue(report.findings().stream()
                .anyMatch(finding -> finding.message().contains("denied by the exposure policy: call_api")));
    }

    @Test
    public void overrideCanRequireAToolSoSilentRemovalFails() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.CHECK, true));
        McpExposurePolicy.Policy expectPrompt = new McpExposurePolicy.Policy(
                Set.of(), Set.of(), Set.of(), Set.of(McpToolCatalog.PROMPT), null);

        McpExposurePolicy.Report report = McpExposurePolicy.evaluate(tools, expectPrompt);

        assertTrue(report.hasError());
        assertTrue(report.findings().stream()
                .anyMatch(finding -> finding.message().contains("expected tool is missing: prompt")));
    }

    @Test
    public void overrideAddsDeniedParameterTokens() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.SNAPSHOT, true, "maxElements", "endpoint"));
        McpExposurePolicy.Policy denyEndpoint = new McpExposurePolicy.Policy(
                Set.of(), Set.of(), Set.of("endpoint"), Set.of(), null);

        McpExposurePolicy.Report report = McpExposurePolicy.evaluate(tools, denyEndpoint);

        assertTrue(report.hasError());
        assertTrue(report.findings().stream()
                .anyMatch(finding -> finding.message().contains("matches 'endpoint'")));
    }

    @Test
    public void parseReadsTheOverrideFile() throws IOException {
        Path file = temp.newFile("exposure.json").toPath();
        Files.writeString(file, """
                {
                  "schema": 1,
                  "extraTools": ["notes"],
                  "denyTools": ["call_api"],
                  "denyParams": ["endpoint"],
                  "expectTools": ["prompt"]
                }
                """, StandardCharsets.UTF_8);

        McpExposurePolicy.Policy policy = McpExposurePolicy.parse(file);

        assertTrue(policy.external());
        assertEquals(Set.of("notes"), policy.extraTools());
        assertEquals(Set.of("call_api"), policy.denyTools());
        assertEquals(Set.of("endpoint"), policy.denyParams());
        assertEquals(Set.of("prompt"), policy.expectTools());
        assertTrue(policy.describe().contains("1 extra"));
    }

    @Test
    public void parseRejectsUnknownKeysInsteadOfIgnoringThem() throws IOException {
        Path file = temp.newFile("exposure.json").toPath();
        Files.writeString(file, "{\"extraTool\": [\"notes\"]}", StandardCharsets.UTF_8);

        IOException error = assertThrows(IOException.class, () -> McpExposurePolicy.parse(file));
        assertTrue(error.getMessage().contains("unknown key 'extraTool'"));
    }

    @Test
    public void parseRejectsInvalidNamesAndNewerSchema() throws IOException {
        Path badName = temp.newFile("bad-name.json").toPath();
        Files.writeString(badName, "{\"extraTools\": [\"Notes\"]}", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> McpExposurePolicy.parse(badName));

        Path newer = temp.newFile("newer.json").toPath();
        Files.writeString(newer, "{\"schema\": 2}", StandardCharsets.UTF_8);
        IOException error = assertThrows(IOException.class, () -> McpExposurePolicy.parse(newer));
        assertTrue(error.getMessage().contains("unsupported exposure policy schema 2"));
    }

    @Test
    public void loadPrefersTheExplicitFileThenTheStateDirectory() throws IOException {
        Path state = temp.newFolder("state").toPath();
        assertEquals("without a file the baseline applies",
                McpExposurePolicy.builtIn().extraTools(), McpExposurePolicy.load(state).extraTools());

        Files.writeString(state.resolve(McpExposurePolicy.FILE_NAME),
                "{\"extraTools\": [\"notes\"]}", StandardCharsets.UTF_8);
        McpExposurePolicy.Policy fromState = McpExposurePolicy.load(state);
        assertTrue(fromState.external());
        assertEquals(Set.of("notes"), fromState.extraTools());

        Path explicit = temp.newFile("explicit.json").toPath();
        Files.writeString(explicit, "{\"extraTools\": [\"diag\"]}", StandardCharsets.UTF_8);
        System.setProperty(McpExposurePolicy.FILE_PROPERTY, explicit.toString());
        try {
            assertEquals(Set.of("diag"), McpExposurePolicy.load(state).extraTools());
        } finally {
            System.clearProperty(McpExposurePolicy.FILE_PROPERTY);
        }
    }

    @Test
    public void loadFailsWhenTheExplicitFileIsMissing() {
        System.setProperty(McpExposurePolicy.FILE_PROPERTY,
                temp.getRoot().toPath().resolve("absent.json").toString());
        try {
            assertThrows(IOException.class, () -> McpExposurePolicy.load(temp.getRoot().toPath()));
        } finally {
            System.clearProperty(McpExposurePolicy.FILE_PROPERTY);
        }
    }

    @Test
    public void emptyToolsListIsAnErrorRatherThanAnEmptyPass() {
        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(MAPPER.createArrayNode(), McpExposurePolicy.builtIn());

        assertTrue("空数组不该被当成通过", report.hasError());
        assertTrue(report.findings().get(0).message().contains("tools/list is empty"));
    }

    @Test
    public void forbiddenToolVariantsAreCaughtByWordRoot() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool("impact_v2", true));
        tools.add(tool("gen_cases", true));
        tools.add(tool("runFlow", true));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        long errors = report.findings().stream()
                .filter(finding -> finding.message().contains("forbidden tool is exposed"))
                .count();
        assertEquals("改名绕过与驼峰写法都必须被禁止面挡住", 3, errors);

        McpExposurePolicy.Report allowed = McpExposurePolicy.evaluate(
                MAPPER.createArrayNode().add(tool("run_plan", false)), McpExposurePolicy.builtIn());
        assertFalse("run_plan 是已评审例外，不能因为首词是 run 就被判禁止",
                allowed.findings().stream()
                        .anyMatch(finding -> finding.message().contains("forbidden tool is exposed")));
    }

    @Test
    public void nestedPathParametersAreCaught() {
        ObjectNode nested = tool("notes", false);
        //  敏感参数被包一层对象：{"parameters":{"config":{"type":"object","properties":{"path":...}}}}
        ObjectNode parameters = (ObjectNode) nested.path("inputSchema").path("properties");
        ObjectNode configProperty = parameters.putObject("config");
        configProperty.put("type", "object");
        configProperty.putObject("properties").putObject("path").put("type", "string");

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(MAPPER.createArrayNode().add(nested), McpExposurePolicy.builtIn());

        assertTrue("嵌套对象里的 path 也必须被看见: " + report.findings(), report.findings().stream()
                .anyMatch(finding -> finding.message().contains("filesystem-shaped parameter 'config.path'")));
    }

    @Test
    public void plainFeatureParameterIsNotFilesystemShaped() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(McpToolCatalog.PROMPT, true, "feature", "source"));

        McpExposurePolicy.Report report =
                McpExposurePolicy.evaluate(tools, McpExposurePolicy.builtIn());

        assertFalse("feature/source 是业务开关，不是文件系统面: " + report.findings(),
                report.findings().stream()
                        .anyMatch(finding -> finding.message().contains("filesystem-shaped")));
    }

    @Test
    public void nonIntegerSchemaVersionIsRejected() throws Exception {
        Path file = temp.newFile("exposure.json").toPath();
        Files.writeString(file, "{\"schema\":true}", StandardCharsets.UTF_8);

        IOException error = assertThrows(IOException.class, () -> McpExposurePolicy.parse(file));
        assertTrue("schema 必须是整数，true 经 asInt 会伪装成 1: " + error.getMessage(),
                error.getMessage().contains("schema"));
    }

    /** 造一个最小工具定义：annotations.readOnlyHint 决定分组，params 决定参数面。 */
    private static ObjectNode tool(String name, boolean readOnly, String... params) {
        ObjectNode tool = MAPPER.createObjectNode();
        tool.put("name", name);
        ObjectNode annotations = tool.putObject("annotations");
        annotations.put("readOnlyHint", readOnly);
        ObjectNode schema = tool.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        for (String parameter : params) {
            properties.putObject(parameter).put("type", "string");
        }
        return tool;
    }
}