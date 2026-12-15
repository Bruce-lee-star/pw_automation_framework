package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenMarkers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把录制下来的定位符落成<b>页面对象</b>（{@code @RoleElement} 字段），并明确列出补不上的缺口。
 *
 * <h2>为什么页面对象值得生成</h2>
 * <p>Glue/Steps 是"怎么做"，页面对象是"在哪做"。没有页面对象，定位符就散落在生成的 Steps 里，
 * 下次改版页面结构要一处处找；有了它，一个元素一处声明、多场景共用——这也是业务仓现有的写法
 * （{@code LoginPage} 上一排 {@code @RoleElement}）。生成器只做搬运与去重，不改人的设计。</p>
 *
 * <h2>为什么不是所有定位符都能落成字段</h2>
 * <p>业务仓的页面对象是 <b>Role-First</b>：{@code role = AriaRole.TEXTBOX, key/name = ...}。
 * 录制里抓到的 {@code css=#next}、{@code xpath=//div[3]} 这类，转换成字段只会把脆弱的选择器固化进源码——
 * 那比不生成更糟：它会让人误以为"这个元素已经定好了"。所以这类统一进<b>缺口清单</b>（生成成
 * {@code // TODO locator gap: ...} 注释），由人或在有页面快照时由 AI 按无障碍树给出 role/testid 后再补。
 * 缺口是可见的、可被检索的，而不是被悄悄塞进 CSS。</p>
 *
 * <h2>重名与多匹配</h2>
 * <p>字段按"角色 + 可访问名"派生（{@code TEXTBOX + User → userInput}），同名自动加序号；
 * 同一个 {@code role+name} 在录制里出现多次只生成一个字段（多匹配交给运行时 strict 模式暴露，
 * 而不是在生成期猜 nth——猜错会静默点到另一个元素）。</p>
 */
public final class PageObjectGenerator {

    /** 能安全落成 {@code AriaRole} 的角色名（Playwright 枚举里确实存在的那些）。 */
    private static final Set<String> KNOWN_ROLES = Set.of(
            "TEXTBOX", "BUTTON", "LINK", "HEADING", "CHECKBOX", "RADIO", "COMBOBOX", "LISTBOX",
            "OPTION", "MENUITEM", "MENUITEMCHECKBOX", "MENUITEMRADIO", "TAB", "TABLIST", "IMG",
            "IMAGE", "ALERT", "DIALOG", "LIST", "LISTITEM", "TABLE", "ROW", "CELL", "COLUMNHEADER",
            "ROWHEADER", "NAVIGATION", "MAIN", "BANNER", "FORM", "SEARCH", "SWITCH", "SLIDER",
            "SPINBUTTON", "PROGRESSBAR", "TOOLBAR", "TOOLTIP", "TREE", "TREEITEM", "GROUP",
            "ARTICLE", "REGION", "SEPARATOR", "MENU", "MENUBAR", "RADIOGROUP", "NOTE", "STATUS");

    /** 角色 → 字段后缀（读起来像人起的名字：{@code userInput} 比 {@code userTextbox} 好）。 */
    private static final Map<String, String> SUFFIX = Map.ofEntries(
            Map.entry("TEXTBOX", "Input"),
            Map.entry("BUTTON", "Button"),
            Map.entry("LINK", "Link"),
            Map.entry("HEADING", "Heading"),
            Map.entry("CHECKBOX", "Checkbox"),
            Map.entry("RADIO", "Radio"),
            Map.entry("COMBOBOX", "Select"),
            Map.entry("LISTBOX", "List"),
            Map.entry("TAB", "Tab"),
            Map.entry("IMG", "Image"),
            Map.entry("IMAGE", "Image"),
            Map.entry("ALERT", "Alert"),
            Map.entry("DIALOG", "Dialog"),
            Map.entry("CELL", "Cell"),
            Map.entry("ROW", "Row"));

    private PageObjectGenerator() {
    }

    /** 一个定位缺口：原始 canonical + 为什么补不上（写进源码注释与报告，便于人/AI 定点补齐）。 */
    public record Gap(String canonical, String reason) {
    }

    /**
     * 生成结果。
     *
     * @param fieldCount 生成的字段数
     * @param gaps       补不上的定位（已写进源码注释，同时作为清单外传）
     * @param warnings   生成期提醒（例如"用了 text 语义定位，比 role 脆"）
     */
    public record Result(String fileName, String content, int fieldCount, List<Gap> gaps, List<String> warnings) {

        public Result {
            gaps = List.copyOf(gaps);
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * 按命令序列生成页面对象。
     *
     * @param overrides 外部补的定位（canonical → 新的 canonical，通常来自 AI/人看过页面后的结论）。
     *                  只接受 role/testid 两种（Role-First）；其它给法被忽略并记一条提醒——
     *                  否则"补定位"会变成"补一个更脆的 CSS"。
     */
    public static Result generate(String packageName, String className, String featureName,
                                  List<Command> commands, Map<String, String> overrides) {
        Map<String, String> fix = overrides == null ? Map.of() : overrides;
        Map<String, String> fields = new LinkedHashMap<>();
        List<Gap> gaps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (Command command : commands) {
            LocatorSpec target = command.target();
            if (target == null) {
                continue;
            }
            String canonical = target.canonical();
            String effective = fix.getOrDefault(canonical, canonical);
            if (!effective.equals(canonical)) {
                if (isRoleBased(effective)) {
                    warnings.add("locator supplied externally: " + canonical + " -> " + effective);
                } else {
                    warnings.add("locator override ignored (role/testid only): " + canonical + " -> " + effective);
                    effective = canonical;
                }
            }
            Binding binding = bindingOf(effective);
            if (binding == null) {
                if (seen.add("gap:" + canonical)) {
                    gaps.add(new Gap(canonical, gapReason(effective)));
                }
                continue;
            }
            if (!seen.add(binding.key())) {
                continue;
            }
            String field = uniqueField(fields, binding.baseField());
            fields.put(field, binding.annotation());
            if (binding.weak()) {
                warnings.add("element bound by text (weaker than role): " + field + " <- " + canonical);
            }
        }

        StringBuilder out = new StringBuilder();
        out.append("// ").append(CodegenMarkers.GENERATED_MARKER)
                .append(" — pw-agent PageObjectGenerator（Role-First 页面对象）\n");
        out.append("package ").append(packageName).append(";\n\n");
        out.append("import com.hsbc.cmb.hk.dbb.automation.framework.web.page.base.AbstractManagedPage;\n");
        out.append("import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElement;\n");
        out.append("import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.RoleElement;\n");
        out.append("import com.microsoft.playwright.options.AriaRole;\n\n");
        out.append("/**\n");
        out.append(" * 生成的页面对象：元素来自需求/录制的定位符，只做搬运与去重。\n");
        out.append(" * 服务于 feature ").append(featureName == null ? "(unknown)" : featureName).append("。\n");
        out.append(" *\n");
        out.append(" * <p>定位缺失的元素不会伪造 CSS，而是留 {@code // TODO locator gap} 注释：\n");
        out.append(" * 缺口可见，才能被补上；塞一个脆弱选择器进来，只会让人以为它已经定好了。</p>\n");
        out.append(" */\n");
        out.append("public class ").append(className).append(" extends AbstractManagedPage {\n\n");
        for (Map.Entry<String, String> field : fields.entrySet()) {
            out.append("    ").append(field.getValue()).append('\n');
            out.append("    public PageElement ").append(field.getKey()).append(";\n\n");
        }
        if (!gaps.isEmpty()) {
            out.append("    // 定位缺口（需要 role/testid；可由 --locators 提供补全后重跑）：\n");
            for (Gap gap : gaps) {
                out.append("    // TODO locator gap: ").append(gap.canonical())
                        .append(" — ").append(gap.reason()).append('\n');
            }
        }
        out.append("}\n");
        return new Result(className + ".java", out.toString(), fields.size(), gaps, warnings);
    }

    /** 一个可落地的绑定：去重键、字段基名、注解行。 */
    private record Binding(String key, String baseField, String annotation, boolean weak) {
    }

    private static Binding bindingOf(String canonical) {
        Map<String, String> parts = parse(canonical);
        String role = parts.get("role");
        String name = parts.get("name");
        String nameKey = parts.get("nameKey");
        if (role != null) {
            String enumRole = role.toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
            if (!KNOWN_ROLES.contains(enumRole)) {
                return null;
            }
            String suffix = SUFFIX.getOrDefault(enumRole, "Element");
            String stem = nameKey != null && !nameKey.isBlank() ? nameKey : (name == null ? "" : name);
            //  文案是非 ASCII（中文/日文）时 camel() 会把它丢空：退回角色名，别生成一个叫 "Button" 的字段
            String camelStem = camel(stem);
            String baseField = camelStem.isEmpty()
                    ? camel(enumRole.toLowerCase(Locale.ROOT)) + suffix
                    : camelStem + suffix;
            StringBuilder ann = new StringBuilder("@RoleElement(role = AriaRole.").append(enumRole);
            if (nameKey != null && !nameKey.isBlank()) {
                ann.append(", key = \"").append(escape(nameKey)).append('"');
            } else if (name != null && !name.isBlank()) {
                ann.append(", name = \"").append(escape(name)).append("\", exact = false");
            }
            ann.append(')');
            return new Binding("role:" + enumRole + "|" + stem, baseField, ann.toString(), false);
        }
        String testId = parts.get("testid");
        if (testId != null && !testId.isBlank()) {
            return new Binding("testid:" + testId, camel(testId) + "Element",
                    "@RoleElement(testId = \"" + escape(testId) + "\")", false);
        }
        String text = parts.get("text");
        if (text != null && !text.isBlank()) {
            return new Binding("text:" + text, camel(text) + "Text",
                    "@RoleElement(text = \"" + escape(text) + "\", exact = false)", true);
        }
        return null;
    }

    private static String gapReason(String canonical) {
        if (canonical.startsWith("css=") || canonical.startsWith("xpath=")) {
            return "structural selector; needs a role or testid from the page's accessibility tree";
        }
        if (canonical.startsWith("id=")) {
            return "id-only locator; add a role (preferred) or testid";
        }
        return "unsupported locator form";
    }

    private static boolean isRoleBased(String canonical) {
        return canonical.startsWith("role=") || canonical.startsWith("testid=");
    }

    /** 解析 canonical：{@code role=button;name=Submit} / {@code testid=x}（分号只在已知键前当分隔符）。 */
    static Map<String, String> parse(String canonical) {
        Map<String, String> out = new LinkedHashMap<>();
        if (canonical == null || canonical.isBlank()) {
            return out;
        }
        int firstSemicolon = canonical.indexOf(';');
        String head = firstSemicolon < 0 ? canonical : canonical.substring(0, firstSemicolon);
        int eq = head.indexOf('=');
        if (eq < 0) {
            return out;
        }
        out.put(head.substring(0, eq), head.substring(eq + 1));
        String rest = firstSemicolon < 0 ? "" : canonical.substring(firstSemicolon + 1);
        for (String part : rest.split(";")) {
            int split = part.indexOf('=');
            if (split > 0) {
                out.putIfAbsent(part.substring(0, split), part.substring(split + 1));
            }
        }
        return out;
    }

    private static String uniqueField(Map<String, String> fields, String base) {
        String candidate = base == null || base.isBlank() ? "element" : base;
        if (!fields.containsKey(candidate)) {
            return candidate;
        }
        for (int i = 2; i < 100; i++) {
            String next = candidate + i;
            if (!fields.containsKey(next)) {
                return next;
            }
        }
        return candidate + "_";
    }

    /** 可访问名 → 字段名片段：只保留字母数字，首段小写。非 ASCII（如中文文案）会被丢弃。 */
    private static String camel(String raw) {
        StringBuilder sb = new StringBuilder();
        boolean upper = false;
        for (char c : raw == null ? new char[0] : raw.toCharArray()) {
            if (Character.isLetterOrDigit(c) && c < 128) {
                sb.append(upper ? Character.toUpperCase(c) : Character.toLowerCase(c));
                upper = false;
            } else {
                upper = true;
            }
        }
        return sb.toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}