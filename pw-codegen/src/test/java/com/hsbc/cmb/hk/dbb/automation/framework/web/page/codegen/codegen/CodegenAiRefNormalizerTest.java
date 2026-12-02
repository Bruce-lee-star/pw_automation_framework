package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** AI aria snapshot ref 解析契约（纯内存，无浏览器）。 */
public class CodegenAiRefNormalizerTest {

    @Test
    public void refsByRoleAndName_matchesNativeRefs() {
        String snapshot = "- button \"Submit\" [ref=e2]:\n"
                + "  - textbox \"Email\" [ref=f1e3]:\n"
                + "- generic [ref=e4]:";

        Map<String, String> refs = CodegenAiRefNormalizer.refsByRoleAndName(snapshot);

        assertEquals("e2", CodegenAiRefNormalizer.matchRef(refs, "button", "Submit"));
        assertEquals("f1e3", CodegenAiRefNormalizer.matchRef(refs, "textbox", "Email"));
        assertEquals("e4", CodegenAiRefNormalizer.matchRef(refs, "generic", null));
        assertNull("未出现的 role+name 不得回退到别的 ref",
                CodegenAiRefNormalizer.matchRef(refs, "button", "Cancel"));
    }

    @Test
    public void refsByRoleAndName_dropsAmbiguousRoleNamePairs() {
        String snapshot = "- button \"Submit\" [ref=e2]:\n"
                + "- button \"Submit\" [ref=e9]:";

        Map<String, String> refs = CodegenAiRefNormalizer.refsByRoleAndName(snapshot);

        assertNull("同名同 role 两个 ref 不能择一，否则会把错误元素的 locator 挂到字段",
                CodegenAiRefNormalizer.matchRef(refs, "button", "Submit"));
    }

    @Test
    public void refsByRoleAndName_ignoresNonNodeLines() {
        String snapshot = "- /url: https://example.com [ref=e1]\n"
                + "- button \"Submit\" [ref=e2]:";

        Map<String, String> refs = CodegenAiRefNormalizer.refsByRoleAndName(snapshot);

        assertEquals("e2", CodegenAiRefNormalizer.matchRef(refs, "button", "Submit"));
        assertTrue("属性行不应成为可定位节点", refs.size() == 1);
    }
}
