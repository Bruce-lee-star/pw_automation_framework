package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseEndpoint;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseRow;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.Scenario;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 接口案例表 → 追加到同一个 feature 的<b>独立 Scenario</b>。
 *
 * <h2>一行一个案例，不合成 Scenario Outline</h2>
 * <p>表格的一行 = 一条独立 Scenario（不合成 Outline 的 Examples）。理由不是重跑粒度——实测两种运行器
 * 下 Outline 与独立 Scenario 都只重跑失败的那一行；真正的差别在<b>报告口径</b>：Outline 的多行被折叠成
 * 一个父 outcome，独立 Scenario 各算各的 outcome，排查时一眼可见。</p>
 *
 * <h2>feature 只描述 UI 行为，api 能力留给运行时</h2>
 * <p>生成的 Scenario 里<b>没有 api 校验步骤</b>——这与业务仓的既有做法一致：
 * {@code RouteE2EGlue} 按 case 名在 Java 里 switch 出 monitor/mock/modify/delay，
 * {@code LoginSteps} 在业务方法内部注册规则；feature 里始终只有业务动作。
 * 路由能力（monitor / 断言 / mock / modify / delay）怎么用，取决于那条用例当下的业务诉求，
 * 由使用者在运行时动态编排，生成器不替它做决定。</p>
 *
 * <p>因此生成物对表格里的期望（status / code）<b>只提供数据，不提供行为</b>：
 * 期望落在生成的 Steps 类的 {@code API_EXPECTATIONS} 清单里（场景名 → 期望规格），
 * 运行时要做 MONITOR 断言或造 mock 夹具时，直接查这张表即可。</p>
 *
 * <h2>字段值怎么合并</h2>
 * <p>表格里的字段列是<b>接口的入参</b>，需求正文里的输入字段是<b>UI 的字段</b>。两者同名时，
 * 这一行的取值会顶替需求正文的取值（同名不同义时以表格为准——表格才是这个案例的输入）；
 * 不同名时无法注入，只作提醒（页面自己带上该字段的情况是合法的）。</p>
 */
final class ApiCaseScenarioGenerator {

    /** 生成的 Scenario + 期望清单源码 + 提醒。 */
    record Generated(List<Scenario> scenarios, String expectationsSource, List<String> warnings) {
        Generated {
            scenarios = List.copyOf(scenarios);
            warnings = List.copyOf(warnings);
        }
    }

    private ApiCaseScenarioGenerator() {
    }

    /**
     * 生成 api 案例对应的 Scenario。
     *
     * @param featureName  功能名（场景名前缀）
     * @param baseCommands 需求正文解析出的 UI 步骤（所有案例共用同一套骨架）
     * @param tables       接口案例表（可空 / 空）
     */
    static Generated generate(String featureName, List<Command> baseCommands, List<ApiCaseTable> tables) {
        List<Scenario> scenarios = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, String> expectations = new LinkedHashMap<>();
        if (tables == null || tables.isEmpty()) {
            return new Generated(scenarios, "", warnings);
        }
        Set<String> uiFields = uiFieldNames(baseCommands);

        for (ApiCaseTable table : tables) {
            for (ApiCaseEndpoint endpoint : table.endpoints()) {
                List<String> unmatched = unmatchedFields(endpoint, uiFields);
                if (!unmatched.isEmpty()) {
                    warnings.add("接口 " + endpoint.endpoint() + " 的字段 " + String.join("、", unmatched)
                            + " 在需求正文里没有对应的输入字段，这些取值不会写进 UI 操作");
                }
                int index = 0;
                for (ApiCaseRow row : endpoint.rows()) {
                    index++;
                    String name = scenarioName(featureName, endpoint, row, index);
                    Scenario scenario = Scenario.named(name);
                    for (Command cmd : applyRow(baseCommands, row)) {
                        scenario.step(StepPlanCodegenAdapter.toBindingStep(cmd));
                    }
                    scenarios.add(scenario);
                    expectations.put(name, expectationSpec(endpoint, row));
                }
            }
        }
        return new Generated(scenarios, expectationsSource(expectations), warnings);
    }

    /** 需求正文里可写入的输入字段名（小写）：只有它们能被案例行的取值顶替。 */
    private static Set<String> uiFieldNames(List<Command> commands) {
        Set<String> names = new LinkedHashSet<>();
        for (Command cmd : commands) {
            if (cmd.action() == Command.ActionType.FILL && cmd.target() != null && cmd.target().name() != null) {
                names.add(cmd.target().name().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    /** 表格里没有对应 UI 输入字段的列。 */
    private static List<String> unmatchedFields(ApiCaseEndpoint endpoint, Set<String> uiFields) {
        List<String> unmatched = new ArrayList<>();
        for (String field : endpoint.fieldNames()) {
            if (!uiFields.contains(field.toLowerCase(Locale.ROOT))) {
                unmatched.add(field);
            }
        }
        return unmatched;
    }

    /** 用这一行的取值顶替 UI 步骤里同名输入字段的取值。 */
    private static List<Command> applyRow(List<Command> commands, ApiCaseRow row) {
        Map<String, String> values = new LinkedHashMap<>();
        row.fieldValues().forEach((key, value) -> values.put(key.toLowerCase(Locale.ROOT), value));
        List<Command> result = new ArrayList<>(commands.size());
        for (Command cmd : commands) {
            if (cmd.action() == Command.ActionType.FILL && cmd.target() != null && cmd.target().name() != null) {
                String value = values.get(cmd.target().name().toLowerCase(Locale.ROOT));
                if (value != null) {
                    result.add(new Command(cmd.action(), cmd.target(),
                            Map.of("value", value), cmd.expectations()));
                    continue;
                }
            }
            result.add(cmd);
        }
        return result;
    }

    /**
     * 场景名：功能 + 接口 + 这一行的输入与期望。
     *
     * <p>期望写进场景名，是为了让 review 时一眼看到"这条案例要什么"——feature 里不放 api 校验步骤，
     * 但用例的期望不该只存在于代码注释里。</p>
     */
    private static String scenarioName(String featureName, ApiCaseEndpoint endpoint, ApiCaseRow row, int index) {
        StringBuilder name = new StringBuilder(featureName)
                .append(" - ").append(endpoint.endpoint());
        if (!row.fieldValues().isEmpty()) {
            name.append(" - ");
            List<String> pairs = new ArrayList<>();
            row.fieldValues().forEach((key, value) -> pairs.add(key + "=" + value));
            name.append(String.join(", ", pairs));
        } else {
            name.append(" - case ").append(index);
        }
        name.append(" - expect ").append(expectedSummary(row));
        return name.toString();
    }

    /** 期望摘要（人读）：{@code 400/USERNAME_REQUIRED}。 */
    private static String expectedSummary(ApiCaseRow row) {
        StringBuilder expected = new StringBuilder();
        if (row.hasExpectedStatus()) {
            expected.append(row.expectedStatus());
        }
        if (row.hasExpectedCode()) {
            if (expected.length() > 0) {
                expected.append('/');
            }
            expected.append(row.expectedCode());
        }
        return expected.toString();
    }

    /**
     * 期望规格（机读）：{@code endpoint / pattern / method / expectStatus / expectJsonPath}。
     *
     * <p>字段与 {@code RouteDsl} 的 MONITOR 段一一对应，运行时可直接取用：
     * {@code RouteDsl.on(page).api(pattern).monitor().expectStatus(...)}。
     * {@code expectJsonPath} 的值保留 JSON 类型（数字 / 字符串），
     * 因为框架的 JSONPath 比较是「两边都是 Number 才按数值比，否则按 equals」——
     * 类型猜错就是一次必然的假红。</p>
     */
    private static String expectationSpec(ApiCaseEndpoint endpoint, ApiCaseRow row) {
        StringBuilder spec = new StringBuilder();
        spec.append("\"endpoint\", \"").append(escape(endpoint.endpoint())).append("\", ");
        spec.append("\"pattern\", \"").append(escape(endpoint.path())).append("\", ");
        spec.append("\"method\", \"").append(escape(endpoint.httpMethod())).append("\"");
        if (row.hasExpectedStatus()) {
            spec.append(", \"expectStatus\", ").append(row.expectedStatus());
        }
        if (row.hasExpectedCode()) {
            String literal = row.expectedCodeNumber()
                    ? String.valueOf(row.expectedCode())
                    : "\"" + escape(row.expectedCode()) + "\"";
            spec.append(", \"expectJsonPath\", java.util.Map.of(\"$.code\", ").append(literal).append(")");
        }
        return spec.toString();
    }

    /** 期望清单源码（落在生成的 Steps 类里）。 */
    private static String expectationsSource(Map<String, String> expectations) {
        if (expectations.isEmpty()) {
            return "";
        }
        StringBuilder entries = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> entry : expectations.entrySet()) {
            if (!first) {
                //  分隔逗号由这里给：最后一项不能带逗号，否则 Map.of(...) 后面会多出一个逗号表达式
                entries.append(",\n");
            }
            first = false;
            entries.append("                    \"").append(escape(entry.getKey()))
                    .append("\", java.util.Map.of(").append(entry.getValue()).append(")");
        }
        //  不用 String.formatted：格式串里的换行会被 SpotBugs 判成「该用 %n」，而这里的换行
        //  是源码的真实换行（不是转义序列），%n 会把生成物写成平台相关的行分隔符。
        //  缩进按类体成员来（4 空格），生成的源码要能直接读：审阅的人看的就是这份代码。
        return "\n"
                + "    /**\n"
                + "     * 本功能的接口案例期望（场景名 → 期望规格）。\n"
                + "     *\n"
                + "     * <p>feature 只描述 UI 行为，api 的 monitor / 断言 / mock / modify / delay 按业务需求\n"
                + "     * 在运行时动态编排；需要断言或造夹具时，从这张表取期望即可。</p>\n"
                + "     *\n"
                + "     * <p>字段与 {@code RouteDsl} 的 MONITOR 段对应：{@code pattern} / {@code method} /\n"
                + "     * {@code expectStatus} / {@code expectJsonPath}。</p>\n"
                + "     */\n"
                + "    public static final java.util.Map<String, java.util.Map<String, Object>> API_EXPECTATIONS =\n"
                + "            java.util.Map.of(\n"
                + entries
                + "            );\n";
    }

    /** Java 字符串字面量转义。 */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
