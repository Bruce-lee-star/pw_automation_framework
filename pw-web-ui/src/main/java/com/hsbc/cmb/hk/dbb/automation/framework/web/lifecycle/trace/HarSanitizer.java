package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ScrubGate;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;

/**
 * HAR JSON <b>递归脱敏器</b>（公开门面：不暴露任何 Playwright 类型）。
 *
 * <p>HAR 是高危数据面：即使默认 {@code OMIT + MINIMAL}，请求/响应头、Cookie、URL query
 * 仍可能带凭据。本类在 HAR 落盘后、挂报告<b>之前</b>改写整棵 JSON 树：
 * <ul>
 *   <li><b>URL</b>：走 {@link SensitiveDataSanitizer#sanitizeUrl(String)}（去 userinfo、
 *       命中敏感 query 参数则整段移除）；</li>
 *   <li><b>headers / queryString / cookies</b>：按 entry 的 {@code name} 判定，命中敏感键、
 *       Cookie 或值级识别（PAN 等）时整值掩码；其余值仍走文本规则；</li>
 *   <li><b>postData / content.text</b>：先走 {@link SensitiveDataSanitizer#sanitizeBody(String)}
 *       （JSON/XML/form/文本策略链），再走 ScrubGate 文本规则；</li>
 *   <li><b>任意字段</b>：键名命中统一脱敏清单（authorization / token / cookie / pan / ...）
 *       或值按内容判定敏感时整值掩码；其余文本值经 {@code SensitiveDataSanitizer.sanitizeFreeText}
 *       + {@link ScrubGate#scrubText(String)} 双通道，口径与报告侧 ScrubGate 一致。</li>
 * </ul>
 *
 * <p>返回值是<b>新树</b>，绝不改动入参；解析失败抛 {@link IOException}，由调用方 fail-open
 * 降级（不挂残缺 HAR、不影响用例结果）。
 */
public final class HarSanitizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ScrubGate SCRUB = ScrubGate.defaults();

    private enum Ctx {
        NORMAL, HEADERS, QUERY, COOKIES, BODY
    }

    private HarSanitizer() {
    }

    /** 解析并递归脱敏 HAR JSON；返回可直接写入报告挂点的 JSON 文本。 */
    public static String sanitizeJson(String rawJson) throws IOException {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IOException("HAR JSON is empty");
        }
        JsonNode root = MAPPER.readTree(rawJson);
        if (root == null || root.isNull()) {
            throw new IOException("HAR JSON has no root object");
        }
        return MAPPER.writeValueAsString(sanitizeNode(root, null, Ctx.NORMAL));
    }

    /** 脱敏一棵 JSON 子树（包级可见，便于单测直接断言结构）。 */
    static JsonNode sanitizeNode(JsonNode node, String fieldName, int contextOrdinal) {
        return sanitizeNode(node, fieldName, Ctx.values()[contextOrdinal]);
    }

    private static JsonNode sanitizeNode(JsonNode node, String fieldName, Ctx ctx) {
        if (node == null || node.isNull()) {
            return NullNode.getInstance();
        }
        if (node.isObject()) {
            ObjectNode out = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                out.set(key, sanitizeField(key, value, ctx));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            for (JsonNode child : node) {
                out.add(sanitizeNode(child, fieldName, ctx));
            }
            return out;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(sanitizeTextValue(fieldName, node.asText()));
        }
        return node.deepCopy();
    }

    private static JsonNode sanitizeField(String key, JsonNode value, Ctx ctx) {
        //  HAR 的 headers / queryString / cookies 是 [{name,value}] 结构：按 name 判定更精确，
        //    且 Cookie 整值必须掩码（ScrubGate 同口径）。
        if ("headers".equalsIgnoreCase(key)) {
            return sanitizeNamedEntries(value, Ctx.HEADERS);
        }
        if ("querystring".equalsIgnoreCase(key)) {
            return sanitizeNamedEntries(value, Ctx.QUERY);
        }
        if ("cookies".equalsIgnoreCase(key)) {
            return sanitizeNamedEntries(value, Ctx.COOKIES);
        }
        if ("url".equalsIgnoreCase(key) && value.isTextual()) {
            return TextNode.valueOf(sanitizeText(SensitiveDataSanitizer.sanitizeUrl(value.asText())));
        }
        if ("postdata".equalsIgnoreCase(key) || "content".equalsIgnoreCase(key)) {
            return sanitizeNode(value, key, Ctx.BODY);
        }
        if ("text".equalsIgnoreCase(key) && ctx == Ctx.BODY && value.isTextual()) {
            return TextNode.valueOf(sanitizeBodyText(value.asText()));
        }
        if (isSensitiveKey(key) && !value.isContainerNode()) {
            return TextNode.valueOf(mask());
        }
        return sanitizeNode(value, key, ctx);
    }

    private static JsonNode sanitizeNamedEntries(JsonNode value, Ctx ctx) {
        if (value == null || !value.isArray()) {
            return sanitizeNode(value, null, ctx);
        }
        ArrayNode out = MAPPER.createArrayNode();
        for (JsonNode element : value) {
            if (element == null || !element.isObject()) {
                out.add(sanitizeNode(element, null, ctx));
                continue;
            }
            String name = element.path("name").asText("");
            JsonNode rawValue = element.get("value");
            String valueText = rawValue == null || !rawValue.isTextual() ? "" : rawValue.asText();
            boolean mask = ctx == Ctx.COOKIES
                    || isSensitiveKey(name)
                    || SensitiveDataSanitizer.looksSensitiveByValue(valueText);
            ObjectNode entry = (ObjectNode) sanitizeNode(element, null, Ctx.NORMAL);
            if (mask && entry.has("value")) {
                entry.put("value", mask());
            }
            out.add(entry);
        }
        return out;
    }

    private static String sanitizeTextValue(String fieldName, String text) {
        if (isSensitiveKey(fieldName) || SensitiveDataSanitizer.looksSensitiveByValue(text)) {
            return mask();
        }
        return sanitizeText(text);
    }

    private static boolean isSensitiveKey(String key) {
        return key != null && SensitiveDataSanitizer.isSensitiveBodyKey(key);
    }

    /** SensitiveDataSanitizer 的定长掩码（不泄露原值，也不泄露长度）。 */
    private static String mask() {
        return SensitiveDataSanitizer.maskToken();
    }

    /** 普通文本：自由文本规则 + ScrubGate 规则（Bearer/JWT/sk-/base64）。 */
    private static String sanitizeText(String text) {
        return SCRUB.scrubText(SensitiveDataSanitizer.sanitizeFreeText(text));
    }

    /** Body 文本：先走结构化 body 链，再走 ScrubGate 文本规则。 */
    private static String sanitizeBodyText(String text) {
        return SCRUB.scrubText(SensitiveDataSanitizer.sanitizeBody(text));
    }
}
