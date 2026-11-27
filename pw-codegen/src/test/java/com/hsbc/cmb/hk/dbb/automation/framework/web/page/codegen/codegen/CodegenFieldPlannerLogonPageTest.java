package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.LocatorStrategy;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.CodegenEntry;
import org.junit.Assert;
import org.junit.Test;

/** 复现 LogonPage 拾取日志里几个有问题的字段名，锁定修复效果。 */
public class CodegenFieldPlannerLogonPageTest {

    private static CodegenEntry entry(String role, String name, String strategy,
                                      String selector, String css, String nlsKey) {
        return new CodegenEntry(role + "|" + name + "#0", role, name, strategy, 530,
                selector, css, nlsKey, -1);
    }

    @Test
    public void logoHeaderKeepsCamelCase() {
        CodegenEntry e = entry("generic", "", LocatorStrategy.CSS, "#logoHeader", "#logoHeader", "");
        Assert.assertEquals("logoHeader", CodegenFieldPlanner.baseFieldName(e, false));
    }

    @Test
    public void structuralSelectorYieldsToNlsKey() {
        CodegenEntry e = entry("link", "Replace security device with Mobile Security Key",
                LocatorStrategy.ROLE_WITH_NAME, "role=link[name=Nls.t(\"tab_hsbc_app\")]",
                "#namecheck-right-heading-1 a[class*=\"sub-title4\"]", "tab_hsbc_app");
        Assert.assertEquals("tabHsbcAppLink", CodegenFieldPlanner.baseFieldName(e, false));
    }

    @Test
    public void headingSentenceBeatsStructuralCss() {
        CodegenEntry e = entry("heading", "New to online banking?", LocatorStrategy.ROLE,
                "role=heading[name=\"New to online banking?\"]",
                "h3.sub-title2:has(+ #enrol-now)", "");
        Assert.assertEquals("newToOnlineBankingTitle", CodegenFieldPlanner.baseFieldName(e, false));
    }
}
