package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * MCP 配置/清单/回执 JSON 中整数字段的无损读取口径。
 *
 * <p>Jackson 的 {@code asInt()} 会把布尔、小数、字符串甚至超范围整数悄悄归一或截断：
 * {@code true} → {@code 1}、{@code 1.5} → {@code 1}、{@code 4294967296} → {@code 0}。
 * 单靠 {@code canConvertToInt()} 不够——{@code 1.5} 同样返回 {@code true}。
 * 版本/预算这类字段必须只认 JSON 整数字面量，且能无损落入 {@code int}。</p>
 */
public final class McpJsonInts {

    private McpJsonInts() {
    }

    /** 仅当节点是整数字面量且能无损转成 int 时返回其值，否则返回 {@code null}。 */
    public static Integer of(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            return null;
        }
        return node.intValue();
    }
}
