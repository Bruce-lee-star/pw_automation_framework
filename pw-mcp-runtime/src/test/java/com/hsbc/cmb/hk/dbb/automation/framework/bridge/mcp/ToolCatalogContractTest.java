package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 工具目录的自洽契约：{@code tools/list} 暴露的东西、服务端参数校验认的东西、required 表必须是同一份事实。
 *
 * <p>这类问题的特征是"加工具时漏改一处"：目录里出现了、校验器不认（所有参数被拒），或者
 * schema 写了必填而 {@code requiredArguments} 没写（必填不生效）。两者都不会编译失败，
 * 只会在某次调用里静默变成奇怪的 -32602，所以必须有一条用例当场把它们对上。</p>
 */
public class ToolCatalogContractTest {

    @Test
    public void everyExposedToolHasCoherentArgumentSurface() {
        for (boolean browserTools : new boolean[] {true, false}) {
            JsonNode tools = McpToolCatalog.tools(browserTools, browserTools);
            assertTrue("tool list must not be empty", tools.size() > 0);
            for (JsonNode tool : tools) {
                String name = tool.path("name").asText();
                assertTrue("tool listed but not exposed: " + name, McpToolCatalog.isExposed(name));
                Set<String> allowed = McpToolCatalog.allowedArguments(name);
                Set<String> required = McpToolCatalog.requiredArguments(name);
                assertTrue("required must also be allowed for " + name, allowed.containsAll(required));

                JsonNode schema = tool.path("inputSchema");
                Set<String> declared = new LinkedHashSet<>();
                schema.path("properties").fieldNames().forEachRemaining(declared::add);
                assertEquals("schema properties must equal allowedArguments for " + name,
                        declared, allowed);

                List<String> requiredInSchema = new ArrayList<>();
                schema.path("required").forEach(node -> requiredInSchema.add(node.asText()));
                assertEquals("schema required must equal requiredArguments for " + name,
                        new LinkedHashSet<>(requiredInSchema), required);
            }
        }
    }

    @Test
    public void toolNamesAreUniqueAndSchemaIsSharedWithValidation() {
        JsonNode tools = McpToolCatalog.tools(true, true, true);
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText();
            assertTrue("duplicate tool name in tools/list: " + name, names.add(name));
            //  McpProtocol 校验用的 schema 必须是 tools/list 里的同一份，否则广告面与强制面会分叉。
            assertEquals("validation schema must match the advertised schema for " + name,
                    tool.path("inputSchema"), McpToolCatalog.toolSchema(name));
        }
    }
}