package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 规范化：把「内容相同但顺序/数值写法不同」的形态折成同一可比较形态。
 *
 * <p>这是 G4/I5 的唯一实现点：<b>比较前必排序</b>，否则 Map 迭代顺序、JSON 键顺序、{@code 1} 与
 * {@code 1.0} 都会造成假差异，报告一上线就是噪音海。</p>
 *
 * <ul>
 *   <li>Map：键升序（Header 名先小写）；值保留大小写。</li>
 *   <li>JSON Object：递归按键排序。</li>
 *   <li>JSON Array：保序；{@code array.order.sensitive=false} 时元素规范化后排序做多重集比较。</li>
 *   <li>数值：{@link BigDecimal#stripTrailingZeros()} 后比较。</li>
 *   <li>字符串：去首尾空白；内部空白保留。</li>
 *   <li>null 与缺失：统一为 {@code null} 节点（比较时按"空"处理）。</li>
 * </ul>
 */
public final class Canonicalizer {

    /** 缺失字段的统一标记：既不是 null 也不是空串，避免与业务值混淆。 */
    public static final String ABSENT = "<absent>";

    private final boolean arrayOrderSensitive;
    private final List<String> volatileJsonPaths;

    public Canonicalizer(boolean arrayOrderSensitive, List<String> volatileJsonPaths) {
        this.arrayOrderSensitive = arrayOrderSensitive;
        this.volatileJsonPaths = volatileJsonPaths == null ? List.of() : List.copyOf(volatileJsonPaths);
    }

    /** 是否命中易变 JSON path（{@code $..timestamp} / {@code $..time} 等）。 */
    public boolean isVolatilePath(String path) {
        if (path == null) {
            return false;
        }
        String leaf = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
        leaf = stripIndexSuffix(leaf);
        for (String pattern : volatileJsonPaths) {
            String name = pattern.startsWith("$..") ? pattern.substring(3) : pattern;
            if (name.equalsIgnoreCase(leaf)) {
                return true;
            }
        }
        return false;
    }

    private static String stripIndexSuffix(String leaf) {
        int bracket = leaf.indexOf('[');
        return bracket < 0 ? leaf : leaf.substring(0, bracket);
    }

    /** 规范化一棵 JSON 树（不修改入参）。 */
    public JsonNode canonicalize(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(e -> sorted.put(e.getKey(), canonicalize(e.getValue())));
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            List<JsonNode> items = new ArrayList<>();
            node.forEach(child -> items.add(canonicalize(child)));
            if (!arrayOrderSensitive) {
                items.sort((a, b) -> a.toString().compareTo(b.toString()));
            }
            items.forEach(out::add);
            return out;
        }
        if (node.isNumber()) {
            return JsonNodeFactory.instance.numberNode(
                    new BigDecimal(node.asText()).stripTrailingZeros());
        }
        if (node.isTextual()) {
            return TextNode.valueOf(node.asText().strip());
        }
        return node;
    }

    /** 规范化 Map：键升序，Header 名按小写参与排序但保留原名。 */
    public static Map<String, String> canonicalMap(Map<String, String> source, boolean header) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> sorted = new TreeMap<>(
                header ? String.CASE_INSENSITIVE_ORDER
                        : (a, b) -> a.toLowerCase(Locale.ROOT).compareTo(b.toLowerCase(Locale.ROOT)));
        source.forEach((k, v) -> sorted.put(String.valueOf(k), v == null ? "" : v.strip()));
        return sorted;
    }

    /** 规范化文本：去 BOM、{@code \r\n → \n}、去首尾空白。 */
    public static String canonicalText(String text) {
        if (text == null) {
            return null;
        }
        String value = text;
        if (value.startsWith("\uFEFF")) {
            value = value.substring(1);
        }
        return value.replace("\r\n", "\n").replace('\r', '\n').strip();
    }
}