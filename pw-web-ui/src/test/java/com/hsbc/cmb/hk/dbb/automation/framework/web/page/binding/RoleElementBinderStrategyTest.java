package com.hsbc.cmb.hk.dbb.automation.framework.web.page.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElement;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.RoleElement;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.junit.Test;

import java.lang.reflect.Field;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * @RoleElement 绑定期的可观测性：字段必须明确记录实际采用的 Playwright 定位 API，
 * 便于排查"这个元素到底走的是 getByRole 还是 getByText"。
 */
public class RoleElementBinderStrategyTest {

    static class FakePage extends BasePage {
        static final Page MOCK = mock(Page.class, RETURNS_DEEP_STUBS);

        @Override
        public Page getPage() {
            return MOCK;
        }

        @RoleElement(role = AriaRole.BUTTON, name = "Continue")
        public PageElement byRoleName;

        @RoleElement(text = "提交")
        public PageElement byText;

        @RoleElement(label = "用户名")
        public PageElement byLabel;

        @RoleElement(placeholder = "请输入")
        public PageElement byPlaceholder;

        @RoleElement(testId = "submit-btn")
        public PageElement byTestId;

        @RoleElement(role = AriaRole.LISTITEM)
        public PageElement byRoleOnly;
    }

    @Test
    public void strategyReflectsActualPlaywrightApi() throws Exception {
        assertEquals("getByRole(name:String)", strategyOf("byRoleName"));
        assertEquals("getByText", strategyOf("byText"));
        assertEquals("getByLabel", strategyOf("byLabel"));
        assertEquals("getByPlaceholder", strategyOf("byPlaceholder"));
        assertEquals("getByTestId(.or locator)", strategyOf("byTestId"));
        assertEquals("getByRole(no-name)", strategyOf("byRoleOnly"));
    }

    @Test
    public void strategyIsVisibleInSelectorDescription() throws Exception {
        FakePage fp = new FakePage();
        for (Field f : FakePage.class.getDeclaredFields()) {
            RoleElement a = f.getAnnotation(RoleElement.class);
            if (a != null) new RoleElementBinder(fp).bind(f, a);
        }
        assertTrue("role 字段描述须带 via:getByRole",
                fp.byRoleName.getSelector().contains("[via:getByRole(name:String)]"));
        assertTrue("text 字段描述须带 via:getByText",
                fp.byText.getSelector().contains("[via:getByText]"));
    }

    /** 漏传 @RoleFile：bind 异常消息必须带出 "NO @RoleFile" 根因，不能只有字段名。 */
    @Test
    public void missingRoleFile_rootCauseIsInMessage() throws Exception {
        class NoFilePage extends BasePage {
            static final Page MOCK = mock(Page.class, RETURNS_DEEP_STUBS);

            @Override
            public Page getPage() {
                return MOCK;
            }

            @RoleElement(role = AriaRole.BUTTON, key = "submit")
            public PageElement submit;
        }
        try {
            // BasePage 构造器会绑定 @RoleElement 字段，漏传 @RoleFile 在此即抛出。
            new NoFilePage();
            org.junit.Assert.fail("漏传 @RoleFile 应抛异常");
        } catch (ElementException e) {
            assertTrue("异常消息须含字段名", e.getMessage().contains("submit"));
            assertTrue("异常消息须含根因 NO @RoleFile，便于直接定位",
                    e.getMessage().contains("NO @RoleFile"));
            assertTrue("异常消息须含修复指引", e.getMessage().contains("Fix options"));
            assertTrue("根因须保留在 cause 链", e.getCause() != null);
        }
    }

    private static String strategyOf(String fieldName) throws Exception {
        Field f = FakePage.class.getDeclaredField(fieldName);
        return RoleElementBinder.describePlaywrightStrategy(f.getAnnotation(RoleElement.class));
    }
}
