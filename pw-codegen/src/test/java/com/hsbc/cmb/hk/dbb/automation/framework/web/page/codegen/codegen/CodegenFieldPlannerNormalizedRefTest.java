package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;

/** AI ref normalize 代码只进 REVIEW 注释、不改写定位注解的生成契约。 */
public class CodegenFieldPlannerNormalizedRefTest {

    @Test
    public void normalizedLocator_isSurfacedAsReviewComment_only() {
        String normalized = "getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(\"Submit\"))";
        CodegenEntry e = new CodegenEntry("submit|Submit", "button", "Submit",
                LocatorStrategy.CSS, 500, "#submit", "#submit", null, -1,
                List.of(), List.of(), 1, "button", false,
                CodegenEntry.ROLE_HITS_NOT_APPLICABLE, false)
                .withNormalizedLocator(normalized);

        CodegenFieldPlanner.Plan plan = CodegenFieldPlanner.plan(List.of(e), new String[]{}, Map.of());

        CodegenFieldSpec spec = plan.fields.get(0);
        Assert.assertTrue("字段注解仍走既有 CSS 契约: " + spec.annotation,
                spec.annotation.contains("@Element(\"#submit\")"));
        Assert.assertTrue("归一化代码应作为 REVIEW 元数据可见: " + spec.comment,
                spec.comment != null && spec.comment.contains("[AI-REF]"));
        Assert.assertTrue("注释须带可复制的 normalize 结果: " + spec.comment,
                spec.comment.contains(normalized));
    }
}
