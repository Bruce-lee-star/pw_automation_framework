package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 页面对象生成：Role-First 搬运，不为缺口伪造选择器。 */
public class PageObjectGeneratorTest {

    private static final List<Command> RECORDED = List.of(
            Command.navigate("https://portal/logon"),
            Command.fill(LocatorSpec.role("textbox", "User"), "alice"),
            Command.fill(LocatorSpec.role("textbox", "Password"), "secret"),
            Command.click(LocatorSpec.role("button", "Submit")),
            Command.click(LocatorSpec.css("#legacy-submit")),
            Command.click(LocatorSpec.testId("help-link")),
            Command.assertVisible(LocatorSpec.role("heading", "Home")));

    @Test
    public void role_locators_become_role_element_fields() {
        PageObjectGenerator.Result result = PageObjectGenerator.generate(
                "com.hsbc.tests.logon.page", "LogonLogonPage", "logon", RECORDED, Map.of());

        assertEquals("LogonLogonPage.java", result.fileName());
        assertTrue(result.content().contains("@RoleElement(role = AriaRole.TEXTBOX, name = \"User\", exact = false)"));
        assertTrue(result.content().contains("public PageElement userInput;"));
        assertTrue("testid 直接落 testId", result.content().contains("@RoleElement(testId = \"help-link\")"));
        assertTrue("页面对象继承托管基类", result.content().contains("extends AbstractManagedPage"));
    }

    @Test
    public void css_and_id_are_gaps_not_fields() {
        PageObjectGenerator.Result result = PageObjectGenerator.generate(
                "com.hsbc.tests.logon.page", "LogonLogonPage", "logon", RECORDED, Map.of());

        assertTrue("脆弱选择器只进缺口注释，不固化成字段",
                result.content().contains("TODO locator gap: css=#legacy-submit"));
        assertFalse(result.content().contains("PageElement legacySubmit"));
        assertEquals(1, result.gaps().size());
        assertEquals("#legacy-submit", result.gaps().get(0).canonical().replace("css=", ""));
    }

    @Test
    public void same_role_and_name_yields_one_field() {
        PageObjectGenerator.Result result = PageObjectGenerator.generate(
                "com.hsbc.tests.logon.page", "LogonLogonPage", "logon",
                List.of(Command.click(LocatorSpec.role("button", "Submit")),
                        Command.click(LocatorSpec.role("button", "Submit"))), Map.of());

        assertEquals(1, result.fieldCount());
    }

    @Test
    public void external_override_fills_a_gap_without_touching_the_recording() {
        PageObjectGenerator.Result result = PageObjectGenerator.generate(
                "com.hsbc.tests.logon.page", "LogonLogonPage", "logon", RECORDED,
                Map.of("css=#legacy-submit", "role=button;name=Continue"));

        assertTrue("补上来的定位落成字段", result.content().contains("name = \"Continue\""));
        assertTrue("补定位要在 warnings 里留痕", result.warnings().stream()
                .anyMatch(w -> w.contains("locator supplied externally")));
        assertFalse("缺口注释消失", result.content().contains("// TODO locator gap:"));
        assertTrue(result.gaps().isEmpty());
    }

    @Test
    public void non_ascii_name_falls_back_to_the_role_derived_field_name() {
        PageObjectGenerator.Result result = PageObjectGenerator.generate(
                "com.hsbc.tests.logon.page", "LogonLogonPage", "logon",
                List.of(Command.click(LocatorSpec.role("button", "提交"))), Map.of());

        assertTrue("中文名 camel 成空，回退成角色派生名", result.content().contains("public PageElement buttonButton;"));
    }
}