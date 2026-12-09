package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 歧义候选探针：把 codegen 的定位证据算法收进框架执行侧。
 *
 * <p>边界：页面脚本是框架资源里的<b>固定字符串</b>，只采集 DOM 事实（tag / 属性 / 状态 / 父子锚点 /
 * nth-of-type）；调用方不能传脚本。随机值识别、精确/部分匹配、父子锚点、{@code :has()} / {@code :not()}
 * 与 XPath 兜底均在 Java 侧用 pw-core 的 {@link SelectorStability} 判定，与 codegen 同源。</p>
 *
 * <p>每条候选都在一次固定脚本调用里复核为「页面上唯一且就是当前 hit」才输出；不唯一或指向别处就不给 AI
 * 增加新的歧义。脚本不接收调用方表达式，也不作为 MCP 的 eval 能力暴露。</p>
 */
final class LocatorCandidateProbe {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocatorCandidateProbe.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SCRIPT = loadScript();
    /** 只取 tagName 的框架固定脚本：不接收调用方参数，不作为 MCP eval 能力暴露。 */
    private static final String TAG_SCRIPT = "el => el && el.tagName ? String(el.tagName).toLowerCase() : null";
    /**
     * 批量候选复核：同一固定脚本里完成 CSS/XPath 查询、唯一性与同一性判断，只回传布尔数组。
     * XPathResult.ORDERED_NODE_SNAPSHOT_TYPE = 7。
     */
    private static final String VERIFY_SCRIPT =
            "(el, selectors) => selectors.map(raw => {"
            + " try {"
            + "  let nodes;"
            + "  if (raw.startsWith('css=')) { nodes = document.querySelectorAll(raw.slice(4)); }"
            + "  else if (raw.startsWith('xpath=')) {"
            + "   const result = document.evaluate(raw.slice(6), document, null, 7, null);"
            + "   nodes = []; for (let i = 0; i < result.snapshotLength; i++)"
            + " { nodes.push(result.snapshotItem(i)); }"
            + "  } else { return false; }"
            + "  return nodes.length === 1 && nodes[0] === el;"
            + " } catch (e) { return false; }"
            + "})";

    /** 与 codegen 的短回执口径一致：候选够选，但不把工具结果撑爆。 */
    private static final int MAX_ALTERNATIVES = 6;
    private static final int MAX_GENERATED = 40;
    private static final int MAX_PREFIX_CANDIDATES = 8;
    private static final int MAX_XPATH_CANDIDATES = 6;
    private static final int MAX_VALUE_CHARS = 200;

    /** 属性优先级：业务契约 &gt; 稳定 id &gt; 语义属性 &gt; 表单属性 &gt; 文案属性。 */
    private static final List<String> ATTR_PRIORITY = List.of(
            "data-testid", "id", "data-i18n", "data-qa", "data-test",
            "aria-label", "name", "placeholder", "title", "alt", "type", "role", "href", "src");

    /** 状态型属性不单独作身份锚点，只从兄弟/后代收集到 {@code :not()} 弱减法。 */
    private static final List<String> NEGATION_ATTRS = List.of(
            "disabled", "hidden", "inert", "aria-hidden");

    private LocatorCandidateProbe() {
    }

    /**
     * 生成经唯一性与同一性复核的 CSS / XPath 兜底定位符。
     *
     * @param hit            当前命中的 nth locator
     * @param accessibleName ARIA 可访问名，仅作 XPath 文本锚点候选
     * @return 有序、有界、指向当前 hit 的候选 canonical 串
     */
    static List<String> candidates(Locator hit, String accessibleName) {
        ElementHandle handle = null;
        try {
            handle = hit.elementHandle();
            JsonNode root = MAPPER.valueToTree(handle.evaluate(SCRIPT));
            DomFacts facts = parse(root);
            List<String> generated = generate(facts, accessibleName);
            if (generated.isEmpty()) {
                return List.of();
            }
            JsonNode verdicts = MAPPER.valueToTree(handle.evaluate(VERIFY_SCRIPT, generated));
            List<String> out = new ArrayList<>();
            for (int i = 0; i < generated.size() && i < verdicts.size() && out.size() < MAX_ALTERNATIVES; i++) {
                if (verdicts.path(i).asBoolean(false)) {
                    addDistinct(out, generated.get(i));
                }
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            // 候选是建议，不是动作；非法/不可达候选直接丢弃，但留痕便于排查。
            LOGGER.debug("[candidate] probe rejected: {}", e.toString());
            return List.of();
        } finally {
            if (handle != null) {
                handle.dispose();
            }
        }
    }

    /** 密码框三态判定所需的 tagName：只走框架固定脚本，不暴露任意 JS。 */
    static String tagOf(Locator locator) {
        ElementHandle handle = locator.elementHandle();
        try {
            Object raw = handle.evaluate(TAG_SCRIPT);
            return raw == null ? null : String.valueOf(raw);
        } finally {
            handle.dispose();
        }
    }

    private static List<String> generate(DomFacts facts, String accessibleName) {
        List<String> out = new ArrayList<>();
        String selfTag = tagOf(facts.self());
        if (selfTag.isEmpty()) {
            return List.of();
        }

        String baseCss = cssBase(facts.self(), selfTag);
        attrSelectors(facts.self().attrs(), selfTag, MAX_PREFIX_CANDIDATES)
                .forEach(selector -> offerCss(out, selfTag + selector));
        addCombos(out, selfTag, facts.self().attrs());
        addNthOfType(out, selfTag, facts.self().nthOfType());
        addHasAnchors(out, selfTag, facts.self().childAnchors(), "");

        for (DomFact ancestor : facts.ancestors()) {
            String head = cssHead(ancestor);
            if (head.isEmpty()) {
                continue;
            }
            offerCss(out, head + " " + baseCss);
            addHasAnchors(out, head, ancestor.childAnchors(), " " + baseCss);
        }

        for (DomFact child : facts.children()) {
            for (String segment : relationSegments(child)) {
                offerCss(out, baseCss + ":has(> " + segment + ")");
            }
        }
        for (DomFact sibling : facts.siblings()) {
            for (String segment : relationSegments(sibling)) {
                offerCss(out, baseCss + ":has(+ " + segment + ")");
                offerCss(out, baseCss + ":has(~ " + segment + ")");
            }
        }
        for (DomFact ancestor : facts.ancestors()) {
            for (String segment : relationSegments(ancestor)) {
                offerCss(out, segment + " > " + baseCss);
            }
        }
        for (String negation : negations(facts)) {
            offerCss(out, baseCss + ":not(" + negation + ")");
        }
        // CSS 与 XPath 分别保留预算，避免结构性 CSS 候选先占满额度而挤掉 XPath 兜底。
        List<String> xpaths = new ArrayList<>();
        addXpathAnchors(xpaths, facts, accessibleName);
        out.addAll(xpaths);
        return List.copyOf(out);
    }

    private static DomFacts parse(JsonNode root) {
        return new DomFacts(
                parseFact(root.path("self")),
                parseFacts(root.path("ancestors")),
                parseFacts(root.path("children")),
                parseFacts(root.path("siblings")));
    }

    private static List<DomFact> parseFacts(JsonNode array) {
        List<DomFact> out = new ArrayList<>();
        if (array.isArray()) {
            array.forEach(node -> out.add(parseFact(node)));
        }
        return List.copyOf(out);
    }

    private static DomFact parseFact(JsonNode node) {
        return new DomFact(
                node.path("tag").asText(""),
                parseAttrs(node.path("attrs")),
                parseAttrs(node.path("state")),
                node.path("nthOfType").asInt(1),
                node.path("direct").asBoolean(false),
                parseFacts(node.path("childAnchors")));
    }

    private static Map<String, String> parseAttrs(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> out.put(entry.getKey(), entry.getValue().asText()));
        }
        return Map.copyOf(out);
    }

    private static void offerCss(List<String> out, String css) {
        if (out.size() < MAX_GENERATED && !css.isBlank()) {
            addDistinct(out, LocatorSpec.css(css).canonical());
        }
    }

    private static void offerXpath(List<String> out, String xpath) {
        if (out.size() < MAX_GENERATED && !xpath.isBlank()) {
            addDistinct(out, LocatorSpec.xpath(xpath).canonical());
        }
    }

    private static void addDistinct(List<String> out, String candidate) {
        if (!out.contains(candidate)) {
            out.add(candidate);
        }
    }

    private static String cssBase(DomFact self, String selfTag) {
        List<String> selectors = attrSelectors(self.attrs(), selfTag, 1);
        return selfTag + (selectors.isEmpty() ? "" : selectors.get(0));
    }

    private static String cssHead(DomFact fact) {
        String tag = tagOf(fact);
        if (tag.isEmpty() || "html".equals(tag) || "body".equals(tag)) {
            return "";
        }
        List<String> selectors = attrSelectors(fact.attrs(), tag, 1);
        if (selectors.isEmpty()) {
            return tag;
        }
        return tag + selectors.get(0);
    }

    private static List<String> attrSelectors(Map<String, String> attrs, String tag, int limit) {
        List<String> out = new ArrayList<>();
        for (String attr : ATTR_PRIORITY) {
            if (out.size() >= limit) {
                break;
            }
            String value = attrs.get(attr);
            if (!exposable(attr, value)) {
                continue;
            }
            if (SelectorStability.isStable(value)) {
                out.add(attrSelector(attr, "=", value));
                continue;
            }
            String prefix = SelectorStability.stablePrefix(value);
            String suffix = SelectorStability.stableSuffix(value);
            if (!prefix.isEmpty()) {
                out.add(attrSelector(attr, "^=", prefix));
            }
            if (!suffix.isEmpty()) {
                out.add(attrSelector(attr, "$=", suffix));
            }
            for (String token : SelectorStability.stableTokens(value)) {
                if (out.size() >= limit) {
                    break;
                }
                out.add(attrSelector(attr, "*=", token));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 属性值进入候选前的数据最小化门禁：URL、查询串、账号与凭据字样不写进候选。
     * 稳定片段仍可用，但整值含这些信息时宁可不生成候选。
     */
    private static boolean exposable(String attr, String value) {
        if (value == null || value.isBlank() || value.length() > MAX_VALUE_CHARS) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains("://") || lower.contains("?") || lower.contains("@")
                || lower.contains("token=") || lower.contains("secret") || lower.contains("password")) {
            return false;
        }
        if (("href".equals(attr) || "src".equals(attr)) && (lower.contains("/") || lower.contains(":"))) {
            return false;
        }
        return true;
    }

    private static void addCombos(List<String> out, String selfTag, Map<String, String> attrs) {
        List<String> stable = new ArrayList<>();
        for (String attr : ATTR_PRIORITY) {
            String value = attrs.get(attr);
            if (exposable(attr, value) && SelectorStability.isStable(value)) {
                stable.add(attrSelector(attr, "=", value));
            }
            if (stable.size() >= 3) {
                break;
            }
        }
        for (int i = 0; i < stable.size() && out.size() < MAX_GENERATED; i++) {
            for (int j = i + 1; j < stable.size() && out.size() < MAX_GENERATED; j++) {
                offerCss(out, selfTag + stable.get(i) + stable.get(j));
            }
        }
    }

    private static void addNthOfType(List<String> out, String selfTag, int nthOfType) {
        if (nthOfType > 0) {
            offerCss(out, selfTag + ":nth-of-type(" + nthOfType + ")");
        }
    }

    private static void addHasAnchors(List<String> out, String head, List<DomFact> anchors, String tail) {
        if (head.isEmpty()) {
            return;
        }
        for (DomFact anchor : anchors) {
            if (out.size() >= MAX_GENERATED) {
                return;
            }
            String tag = tagOf(anchor);
            List<String> selectors = attrSelectors(anchor.attrs(), tag, 1);
            if (selectors.isEmpty()) {
                continue;
            }
            String argument = (anchor.direct() ? "> " : "") + tag + selectors.get(0);
            offerCss(out, head + ":has(" + argument + ")" + tail);
        }
    }

    private static List<String> relationSegments(DomFact fact) {
        String tag = tagOf(fact);
        if (tag.isEmpty()) {
            return List.of();
        }
        List<String> selectors = attrSelectors(fact.attrs(), tag, 2);
        List<String> out = new ArrayList<>();
        selectors.forEach(selector -> out.add(tag + selector));
        return List.copyOf(out);
    }

    /** 只用相关节点上真实存在的状态做减法；自身带该状态时跳过，避免把自己排除掉。 */
    private static List<String> negations(DomFacts facts) {
        List<DomFact> related = new ArrayList<>(facts.ancestors());
        related.addAll(facts.children());
        related.addAll(facts.siblings());
        List<String> out = new ArrayList<>();
        for (String attr : NEGATION_ATTRS) {
            if (stated(facts.self(), attr)) {
                continue;
            }
            for (DomFact fact : related) {
                if (stated(fact, attr)) {
                    out.add(negationSelector(attr));
                    break;
                }
            }
        }
        return List.copyOf(out);
    }

    private static boolean stated(DomFact fact, String attr) {
        String value = fact.state().get(attr);
        if (value == null) {
            return false;
        }
        return !"aria-hidden".equals(attr) || "true".equalsIgnoreCase(value);
    }

    private static String negationSelector(String attr) {
        return "aria-hidden".equals(attr) ? "[aria-hidden=\"true\"]" : "[" + attr + "]";
    }

    private static void addXpathAnchors(List<String> out, DomFacts facts, String accessibleName) {
        String selfTag = tagOf(facts.self());
        if (selfTag.isEmpty()) {
            return;
        }
        List<String> selfPreds = xpathPredicates(facts.self().attrs());
        List<String> generic = selfPreds.isEmpty() ? List.of("") : selfPreds;
        for (DomFact child : facts.self().childAnchors()) {
            List<String> preds = xpathPredicates(child.attrs());
            if (preds.isEmpty()) {
                continue;
            }
            for (String pred : preds) {
                offerXpath(out, "//" + selfTag + generic.get(0) + "[.//*" + pred + "]");
            }
        }
        for (DomFact ancestor : facts.ancestors()) {
            String ancTag = tagOf(ancestor);
            List<String> ancPreds = xpathPredicates(ancestor.attrs());
            for (DomFact inner : ancestor.childAnchors()) {
                List<String> innerPreds = xpathPredicates(inner.attrs());
                if (!innerPreds.isEmpty()) {
                    ancPreds = merge(ancPreds, "[.//*" + innerPreds.get(0) + "]");
                }
            }
            if (ancPreds.isEmpty()) {
                continue;
            }
            for (String pred : ancPreds) {
                for (String selfPred : generic) {
                    offerXpath(out, "//" + ancTag + pred + "//" + selfTag + selfPred);
                }
            }
        }
        if (accessibleName != null && !accessibleName.isBlank()) {
            offerXpath(out, "//" + selfTag + "[normalize-space(.)="
                    + xpathLiteral(accessibleName) + "]");
        }
    }

    private static List<String> xpathPredicates(Map<String, String> attrs) {
        List<String> out = new ArrayList<>();
        for (String attr : ATTR_PRIORITY) {
            if (out.size() >= MAX_XPATH_CANDIDATES) {
                break;
            }
            String value = attrs.get(attr);
            if (!exposable(attr, value)) {
                continue;
            }
            if (SelectorStability.isStable(value)) {
                out.add("[@" + attr + "=" + xpathLiteral(value) + "]");
                continue;
            }
            String prefix = SelectorStability.stablePrefix(value);
            if (!prefix.isEmpty()) {
                out.add("[starts-with(@" + attr + "," + xpathLiteral(prefix) + ")]");
            }
            for (String token : SelectorStability.stableTokens(value)) {
                if (out.size() >= MAX_XPATH_CANDIDATES) {
                    break;
                }
                out.add("[contains(@" + attr + "," + xpathLiteral(token) + ")]");
            }
        }
        return List.copyOf(out);
    }

    private static List<String> merge(List<String> base, String suffix) {
        List<String> out = new ArrayList<>();
        for (String item : base) {
            out.add(item + suffix);
        }
        if (out.isEmpty()) {
            out.add(suffix);
        }
        return List.copyOf(out);
    }

    private static String tagOf(DomFact fact) {
        String tag = fact.tag() == null ? "" : fact.tag().toLowerCase(Locale.ROOT);
        return tag.matches("[a-z][a-z0-9-]*") ? tag : "";
    }

    private static String attrSelector(String attr, String operator, String value) {
        return "[" + attr + operator + "\"" + cssEscape(value) + "\"]";
    }

    private static String cssEscape(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '"') {
                sb.append('\\').append(c);
            } else if (c < 0x20 || c == 0x7f) {
                sb.append(String.format(Locale.ROOT, "\\%06x ", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String xpathLiteral(String value) {
        if (!value.contains("'")) {
            return "'" + value + "'";
        }
        String[] parts = value.split("'", -1);
        StringBuilder sb = new StringBuilder("concat(");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append(", \"'\",");
            }
            sb.append("'").append(parts[i]).append("'");
        }
        return sb.append(')').toString();
    }

    private static String loadScript() {
        try (InputStream stream = LocatorCandidateProbe.class.getResourceAsStream(
                "/web/agent/locator-candidates.js")) {
            if (stream == null) {
                throw new IllegalStateException("missing locator-candidates.js resource");
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read locator-candidates.js", e);
        }
    }

    private record DomFact(String tag, Map<String, String> attrs, Map<String, String> state,
                           int nthOfType, boolean direct, List<DomFact> childAnchors) {
    }

    private record DomFacts(DomFact self, List<DomFact> ancestors,
                            List<DomFact> children, List<DomFact> siblings) {
    }
}
