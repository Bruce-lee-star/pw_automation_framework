package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsText;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 浏览器无关的"定位符"描述（设计 §4.4 + §4.5 Role-First 定位梯队）。
 *
 * <p>Playwright 最稳健、官方首推的定位方式是 <b>Role 定位</b>（{@code page.getByRole(role, {name})}），
 * 它基于无障碍语义而非 DOM 结构 / CSS，能扛住重构；Playwright MCP 本身也是无障碍树驱动的。
 * 因此本框架把 <b>ROLE 作为第一梯队</b>，其余作为逐级回退：</p>
 *
 * <ol>
 *   <li>{@code ROLE}     —— {@code getByRole(role, {name})}（最强，语义稳定）</li>
 *   <li>{@code TEST_ID}  —— {@code getByTestId(...)}（显式测试契约）</li>
 *   <li>{@code ID}       —— {@code #id}（稳定 DOM id 兜底）</li>
 *   <li>{@code TEXT}     —— {@code getByText(...)}（文案兜底，易变）</li>
 *   <li>{@code CSS}      —— 任意 CSS（最脆，仅兜底）</li>
 *   <li>{@code XPATH}    —— XPath 表达式（兼容历史资产与"兄弟/文本谓词"场景；不穿透 shadow DOM）</li>
 * </ol>
 *
 * <p>canonical 字符串作为快照索引键与命令目标，可在 pw-core（无浏览器依赖）与实现层之间无损传递。</p>
 *
 * <p><b>多语言（§4.7）</b>：ROLE 梯队的可访问名有两种表达——字面文案 {@code name=} 与 NLS key
 * {@code nameKey=}。多语言环境下<b>一律用 key</b>（{@link #roleOfKey(String, String, int)}），
 * 执行期经 {@link #localize(NlsCatalog)} 解析为当前语言文案；这与 codegen 的
 * {@code role=button[name=Nls.t("login.submit")]} 完全同义，是"一份资产跑所有语言"的前提。</p>
 */
public final class LocatorSpec {

    /** 定位策略梯队（值越小越优先）。 */
    public enum Strategy { ROLE, TEST_ID, ID, TEXT, CSS, XPATH }

    private final Strategy strategy;
    private final Map<String, String> attrs;   // role/name/nth/testId/id/text/css/xpath

    /** canonical 串里允许作为属性键出现的全部名字（切分时用于判定 {@code ;} 是否为分隔符）。 */
    private static final Set<String> CANONICAL_KEYS =
            Set.of("role", "name", "nameKey", "nth", "testid", "id", "text", "css", "xpath");

    @JsonCreator
    private LocatorSpec(@JsonProperty("strategy") Strategy strategy,
                        @JsonProperty("attrs") Map<String, String> attrs) {
        this.strategy = strategy;
        this.attrs = attrs;
    }

    public Strategy strategy() { return strategy; }
    public String role() { return attrs.get("role"); }
    public String name() { return attrs.get("name"); }

    /**
     * NLS key（多语言环境下的<b>首选</b>角色名来源，设计 §4.7）。
     *
     * <p>与 codegen 的 {@code role=button[name=Nls.t("login.submit")]} 同义：资产里只存 key，
     * 运行期按<b>当前语言</b>解析成实际文案再做 {@code getByRole(role,{name})}。
     * 这样同一份资产可在任意语言下执行，不会因切语言全部失效。</p>
     */
    public String nameKey() { return attrs.get("nameKey"); }
    public String testId() { return attrs.get("testId"); }
    public String id() { return attrs.get("id"); }
    public String text() { return attrs.get("text"); }
    public String css() { return attrs.get("css"); }
    public String xpath() { return attrs.get("xpath"); }
    public int nth() {
        String n = attrs.get("nth");
        return n == null ? 0 : Integer.parseInt(n);
    }

    /**
     * 是否<b>显式</b>声明了 nth（含 0）。
     *
     * <p>快照里同名同 role 会有多个元素，第 0 个也必须带 {@code nth=0}：否则 {@code getByRole}
     * 会命中多个节点而触发 strict violation。未声明 nth 的定位符保持原来的「靠唯一命中」语义。</p>
     */
    public boolean hasNth() {
        return attrs.containsKey("nth");
    }

    /**
     * 复制当前定位符并显式绑定命中序号。
     *
     * <p>歧义诊断必须给出可执行的 nth 候选，而角色 / CSS / XPath 的原始策略不能改变——否则诊断出的
     * 候选与随后动作走的就不是同一条翻译路径。显式 nth（含 0）会覆盖原有值。</p>
     *
     * @param nth 0 基命中序号
     * @return 仅附加/覆盖 nth 的新定位符
     */
    public LocatorSpec withNth(int nth) {
        Map<String, String> copy = new LinkedHashMap<>(attrs);
        copy.put("nth", Integer.toString(nth));
        return new LocatorSpec(strategy, copy);
    }

    /** 规范化字符串，例如 {@code role=checkbox;name=I agree to the terms} 或 {@code testid=purpose}。 */
    public String canonical() {
        StringBuilder sb = new StringBuilder();
        switch (strategy) {
            case ROLE:     sb.append("role=").append(role()); break;
            case TEST_ID:  sb.append("testid=").append(testId()); break;
            case ID:       sb.append("id=").append(id()); break;
            case TEXT:     sb.append("text=").append(text()); break;
            case CSS:      sb.append("css=").append(css()); break;
            case XPATH:    sb.append("xpath=").append(xpath()); break;
            default:       throw new IllegalStateException("unknown strategy");
        }
        if (name() != null) {
            sb.append(";name=").append(name());
        }
        if (nameKey() != null) {
            sb.append(";nameKey=").append(nameKey());
        }
        if (hasNth()) {
            sb.append(";nth=").append(nth());
        }
        return sb.toString();
    }

    // —— 梯队工厂 ——
    public static LocatorSpec role(String role, String name) { return role(role, name, 0); }
    public static LocatorSpec role(String role, String name, int nth) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        if (name != null) {
            m.put("name", name);
        }
        if (nth != 0) {
            m.put("nth", Integer.toString(nth));
        }
        return new LocatorSpec(Strategy.ROLE, m);
    }

    /**
     * 角色 + <b>NLS key</b> 定位（多语言首选，设计 §4.7）。
     *
     * <p>资产侧只保留 key，执行期由 {@link #localize(com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.NlsCatalog)}
     * 解析为当前语言文案——跨语言稳定，语义等价于 codegen 的 {@code Nls.t(key)}。</p>
     */
    public static LocatorSpec roleOfKey(String role, String nameKey) { return roleOfKey(role, nameKey, 0); }

    public static LocatorSpec roleOfKey(String role, String nameKey, int nth) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        if (nameKey != null) {
            m.put("nameKey", nameKey);
        }
        if (nth != 0) {
            m.put("nth", Integer.toString(nth));
        }
        return new LocatorSpec(Strategy.ROLE, m);
    }
    public static LocatorSpec testId(String id) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("testId", id);
        return new LocatorSpec(Strategy.TEST_ID, m);
    }
    public static LocatorSpec id(String id) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", id);
        return new LocatorSpec(Strategy.ID, m);
    }
    public static LocatorSpec text(String text) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("text", text);
        return new LocatorSpec(Strategy.TEXT, m);
    }
    public static LocatorSpec css(String css) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("css", css);
        return new LocatorSpec(Strategy.CSS, m);
    }

    /**
     * XPath 兜底定位（{@code xpath=//div[@id="x"]}）。
     *
     * <p>用于角色梯队覆盖不到的场景：无 role / 无可用名的元素、按兄弟或文本谓词才能分辨的表单、
     * 以及历史资产里已经存在的 {@code xpath=} 串（codegen 的锚定 XPath 兜底产物）。</p>
     *
     * <p><b>语种与能力边界</b>：不穿透 shadow DOM，也进不了 iframe——需要这两种场合请用
     * {@code css=}（页面对象层的 {@code frame=} / shadow 前缀只在 {@code LocatorFactory} 侧生效）。</p>
     */
    public static LocatorSpec xpath(String expr) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("xpath", expr);
        return new LocatorSpec(Strategy.XPATH, m);
    }

    /** 从 canonical 字符串还原（快照索引 → 运行期定位）。 */
    public static LocatorSpec parse(String canonical) {
        Strategy s = null;
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : splitTopLevel(canonical)) {
            int idx = part.indexOf('=');
            if (idx < 0) {
                continue;
            }
            String k = part.substring(0, idx);
            String v = part.substring(idx + 1);
            switch (k) {
                case "role":   s = Strategy.ROLE;    m.put("role", v); break;
                case "testid": s = Strategy.TEST_ID; m.put("testId", v); break;
                case "id":     s = Strategy.ID;      m.put("id", v); break;
                case "text":   s = Strategy.TEXT;    m.put("text", v); break;
                case "css":    s = Strategy.CSS;     m.put("css", v); break;
                case "xpath":  s = Strategy.XPATH;   m.put("xpath", v); break;
                default:       m.put(k, v);
            }
        }
        if (s == null) {
            throw new IllegalArgumentException("Cannot parse LocatorSpec: " + canonical);
        }
        return new LocatorSpec(s, m);
    }

    /**
     * canonical 的键感知切分：只在<b>引号外、括号深度 0、且后续紧跟已知键</b>时才按 {@code ;} 断开。
     *
     * <p>裸 {@code split(";")} 会把合法选择器截断：{@code css=[data-x="a;b"]} 曾被切成
     * {@code [data-x="a} 与 {@code b"]}，前半段语法不完整、语义已改变——这类"改错了还不报错"
     * 比直接抛异常更难排查。XPath 的 {@code contains(text(),'a;b')} 同理。</p>
     */
    private static List<String> splitTopLevel(String canonical) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < canonical.length(); i++) {
            char c = canonical.charAt(i);
            if (quote != 0) {
                // CSS/XPath 属性值里的转义引号不得提前结束 quote 状态，否则 `;name=` 会被误切成新键。
                if (c == '\\' && i + 1 < canonical.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '[' || c == '(' || c == '{') {
                depth++;
            } else if (c == ']' || c == ')' || c == '}') {
                depth = Math.max(0, depth - 1);
            } else if (c == ';' && depth == 0 && startsKey(canonical, i + 1)) {
                out.add(canonical.substring(start, i));
                start = i + 1;
            }
        }
        out.add(canonical.substring(start));
        return out;
    }

    /** 分号后是否紧跟 {@code key=}（键必须在白名单内，且中间不得再出现分号）。 */
    private static boolean startsKey(String s, int at) {
        int eq = s.indexOf('=', at);
        if (eq <= at) {
            return false;
        }
        int semi = s.indexOf(';', at);
        return (semi < 0 || semi > eq) && CANONICAL_KEYS.contains(s.substring(at, eq));
    }

    /** 是否为 NLS key 定位（多语言环境下的首选形态）。 */
    public boolean usesNlsKey() {
        return nameKey() != null;
    }

    /**
     * 解析为「当前语言可执行」的定位符：把 {@code nameKey} 换成该语言下的可见文本。
     *
     * <p>无 catalog、无 key，或该 key 的值是<b>模板</b>（{@code {{var}}}）时原样返回——
     * 模板无法静态求值（真实值由页面注入），须由实现层用正则匹配（见 {@code PlaywrightChannel}）。</p>
     */
    public LocatorSpec localize(NlsCatalog catalog) {
        if (catalog == null || nameKey() == null) {
            return this;
        }
        String raw = catalog.value(nameKey());
        if (NlsText.isTemplate(raw)) {
            return this;
        }
        // 复制属性而非重建：显式 nth=0 必须原样保留（见 hasNth）
        Map<String, String> localized = new LinkedHashMap<>(attrs);
        localized.remove("nameKey");
        localized.put("name", catalog.visibleText(nameKey()));
        return new LocatorSpec(Strategy.ROLE, localized);
    }
}
