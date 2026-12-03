package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 需求文本解析器：把自然语言 / Markdown / Cucumber 风格文本解析为既有 {@link RequirementContext}，
 * 并派生菜单路径、页面引用与测试数据。
 *
 * <p>刻意保持零 LLM、零网络、零文件访问：输入就是需求文本本身，便于 MCP 桥直接消费。
 * 解析规则是保守的——只识别明确的元数据前缀与 Gherkin 关键字，其余行作为验收标准保留，
 * 不臆造业务语义。</p>
 */
public final class RequirementTextSource implements RequirementSource {

    private static final String DEFAULT_SOURCE_NAME = "requirement-text";

    private static final Pattern FEATURE = Pattern.compile("(?i)^\\s*Feature\\s*[:：]\\s*(.+)$");
    private static final Pattern SCENARIO = Pattern.compile("(?i)^\\s*(?:Scenario|场景|用例)\\s*[:：]\\s*(.+)$");
    private static final Pattern URL = Pattern.compile("(?i)^\\s*(?:URL|页面|page)\\s*[:：]\\s*(.+)$");
    private static final Pattern MENU = Pattern.compile("(?i)^\\s*(?:菜单|路径|menu|path)\\s*[:：]\\s*(.+)$");
    private static final Pattern DATA = Pattern.compile("(?i)^\\s*(?:数据|测试数据|data)\\s*[:：]\\s*(.+)$");
    private static final Pattern RULE = Pattern.compile("(?i)^\\s*(?:规则|业务规则|rule)\\s*[:：]\\s*(.+)$");
    private static final Pattern GWT = Pattern.compile("(?i)^\\s*(?:Given|When|Then|And|But)\\s+(.+)$");
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern KEY_VALUE = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_.-]*)\\s*[=:]\\s*(.+)$");
    private static final Pattern MENU_SEPARATOR = Pattern.compile("\\s*(?:->|>|,|，|/)\\s*");

    @Override
    public RequirementContext parse(String source) {
        return parseAnalysis(source).context();
    }

    /** 解析需求文本并保留导航/测试数据等派生信息。 */
    public RequirementTextAnalysis parseAnalysis(String source) {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("requirement text must not be blank");
        }

        List<RequirementEntry> entries = new ArrayList<>();
        Map<String, String> testData = new LinkedHashMap<>();
        List<String> menuLabels = new ArrayList<>();
        String pageRef = "";
        String featureTitle = "";
        String scenarioTitle = null;
        String scenarioRef = "";
        List<String> acceptance = new ArrayList<>();
        List<String> rules = new ArrayList<>();
        int lineNo = 0;

        for (String raw : source.split("\\R")) {
            lineNo++;
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }

            Matcher matcher = FEATURE.matcher(line);
            if (matcher.matches()) {
                featureTitle = matcher.group(1).trim();
                continue;
            }
            matcher = HEADING.matcher(line);
            if (matcher.matches()) {
                if (featureTitle.isEmpty()) {
                    featureTitle = matcher.group(1).trim();
                }
                continue;
            }
            matcher = SCENARIO.matcher(line);
            if (matcher.matches()) {
                if (scenarioTitle != null) {
                    entries.add(entry(scenarioTitle, acceptance, rules, scenarioRef));
                }
                scenarioTitle = matcher.group(1).trim();
                scenarioRef = "line:" + lineNo;
                acceptance = new ArrayList<>();
                rules = new ArrayList<>();
                continue;
            }
            matcher = URL.matcher(line);
            if (matcher.matches()) {
                pageRef = matcher.group(1).trim();
                continue;
            }
            matcher = MENU.matcher(line);
            if (matcher.matches()) {
                menuLabels.addAll(splitMenu(matcher.group(1)));
                continue;
            }
            matcher = DATA.matcher(line);
            if (matcher.matches()) {
                parseData(matcher.group(1), testData);
                continue;
            }
            matcher = RULE.matcher(line);
            if (matcher.matches()) {
                rules.add(matcher.group(1).trim());
                continue;
            }
            matcher = GWT.matcher(line);
            if (matcher.matches()) {
                acceptance.add(line);
                continue;
            }
            matcher = KEY_VALUE.matcher(line);
            if (matcher.matches()) {
                testData.put(matcher.group(1).trim(), matcher.group(2).trim());
                continue;
            }
            if (scenarioTitle != null) {
                acceptance.add(line);
            } else {
                entries.add(entry(line, List.of(), List.of(), "line:" + lineNo));
            }
        }

        if (scenarioTitle != null) {
            entries.add(entry(scenarioTitle, acceptance, rules, scenarioRef));
        }
        if (entries.isEmpty() && !featureTitle.isEmpty()) {
            entries.add(entry(featureTitle, List.of(), List.of(), DEFAULT_SOURCE_NAME));
        }
        if (entries.isEmpty() && (!menuLabels.isEmpty() || !testData.isEmpty() || !pageRef.isEmpty())) {
            entries.add(entry("需求文本", List.of(), List.of(), DEFAULT_SOURCE_NAME));
        }
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("requirement text contains no requirement entry");
        }

        String sourceName = featureTitle.isEmpty() ? DEFAULT_SOURCE_NAME : featureTitle;
        RequirementContext context = new RequirementContext(entries, sourceName, testData);
        return new RequirementTextAnalysis(context, menuLabels, pageRef, testData);
    }

    private static RequirementEntry entry(String title, List<String> acceptance,
                                          List<String> rules, String sourceRef) {
        return new RequirementEntry(new RequirementId("REQ-" + title.hashCode()),
                title, acceptance, rules, sourceRef);
    }

    private static List<String> splitMenu(String value) {
        List<String> labels = new ArrayList<>();
        for (String label : MENU_SEPARATOR.split(value.trim())) {
            if (!label.isBlank()) {
                labels.add(label.trim());
            }
        }
        return labels;
    }

    private static void parseData(String fragment, Map<String, String> target) {
        for (String part : fragment.split("[,;，；]")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int idx = indexOfDelimiter(trimmed);
            if (idx <= 0 || idx == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, idx).trim();
            String value = trimmed.substring(idx + 1).trim();
            if (!key.isEmpty() && !value.isEmpty()) {
                target.put(key, value);
            }
        }
    }

    private static int indexOfDelimiter(String value) {
        int eq = value.indexOf('=');
        int colon = value.indexOf(':');
        int fullColon = value.indexOf('：');
        int idx = eq >= 0 ? eq : Integer.MAX_VALUE;
        if (colon >= 0 && colon < idx) {
            idx = colon;
        }
        if (fullColon >= 0 && fullColon < idx) {
            idx = fullColon;
        }
        return idx == Integer.MAX_VALUE ? -1 : idx;
    }
}
