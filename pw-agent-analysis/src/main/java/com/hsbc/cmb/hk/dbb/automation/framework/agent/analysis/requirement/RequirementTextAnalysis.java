package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 需求文本解析结果：结构化需求上下文 + 导航/测试数据旁路信息。
 *
 * <p>{@link RequirementContext} 是既有分析引擎的正式入参；菜单路径与页面引用是执行期需要的
 * 派生信息，单独承载，避免污染既有契约。</p>
 *
 * @param context     结构化需求上下文
 * @param menuLabels  从需求中提取的逐级菜单文案
 * @param pageRef     页面 URL 或页面引用；空串表示未提供
 * @param testData    从需求中提取的测试数据（字段名 → 值）
 */
public record RequirementTextAnalysis(RequirementContext context,
                                      List<String> menuLabels,
                                      String pageRef,
                                      Map<String, String> testData) {

    public RequirementTextAnalysis {
        menuLabels = menuLabels == null ? List.of() : List.copyOf(menuLabels);
        testData = testData == null ? Map.of() : Map.copyOf(testData);
        pageRef = pageRef == null ? "" : pageRef.trim();
    }

    /** 只读菜单列表。 */
    public List<String> menuLabels() {
        return Collections.unmodifiableList(menuLabels);
    }
}
