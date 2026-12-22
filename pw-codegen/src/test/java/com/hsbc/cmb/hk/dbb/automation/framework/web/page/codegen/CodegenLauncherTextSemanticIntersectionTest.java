package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * V6 文本语义白名单的同一性契约：文本/role 定位器命中集合与拾取元素自身定位器命中集合
 * 必须各自唯一，且交集恰好是该拾取元素。仅凭 `count == 1` 不足以证明二者指向同一目标。
 */
public class CodegenLauncherTextSemanticIntersectionTest {

    private static final String URL = "https://example.test/login";

    private static CodegenEntry entry() {
        return new CodegenEntry("button|Continue#0", "button", "Continue", "ROLE", 100,
                "role=button[name=\"Continue\"]", "#continue", null, 0,
                List.of(), List.of(), 1, "button", false);
    }

    private static CodegenLauncher.Pick pick() {
        return new CodegenLauncher.Pick(1L, 1L, 1, entry(), null, URL, null, false, false, "click");
    }

    @Test
    public void textLocatorMatchingDifferentElementThanPick_isRejected() {
        CodegenLauncher.TextSemanticIdentities ids = new CodegenLauncher.TextSemanticIdentities(
                Set.of("text-2"), Set.of("picked-1"));

        assertFalse("文本定位器唯一但命中另一个元素，不得进白名单",
                CodegenLauncher.isTextSemanticUnique(pick(), entry(), (p, e) -> ids));
    }

    @Test
    public void bothUniqueButEmptyIntersection_isRejected() {
        CodegenLauncher.TextSemanticIdentities ids = new CodegenLauncher.TextSemanticIdentities(
                Set.of("text-a"), Set.of("pick-b"));

        assertFalse("两边各自唯一但交集为空，必须拒绝",
                CodegenLauncher.isTextSemanticUnique(pick(), entry(), (p, e) -> ids));
    }

    @Test
    public void sameTargetAndIntersectionUnique_isAccepted() {
        CodegenLauncher.TextSemanticIdentities ids = new CodegenLauncher.TextSemanticIdentities(
                Set.of("same-element"), Set.of("same-element"));

        assertTrue("文本定位器、拾取定位器与交集都唯一指向同一元素时才能进白名单",
                CodegenLauncher.isTextSemanticUnique(pick(), entry(), (p, e) -> ids));
    }
}
