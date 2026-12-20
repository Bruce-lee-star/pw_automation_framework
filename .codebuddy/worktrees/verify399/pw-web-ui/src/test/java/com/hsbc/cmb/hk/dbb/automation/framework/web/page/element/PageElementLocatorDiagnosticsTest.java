package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.Test;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PageElement 的静态定位诊断（IDE 调试可见）与 count() 失败异常的可读性。
 */
public class PageElementLocatorDiagnosticsTest {

    private static BasePage bp() {
        BasePage bp = mock(BasePage.class, RETURNS_DEEP_STUBS);
        return bp;
    }

    @Test
    public void toString_showsStaticLocatorMode_withoutDomQuery() {
        BasePage bp = bp();

        PageElement css = new PageElement("#username", bp);
        assertTrue("CSS 元素 toString 须标注 {css}", css.toString().contains("{css}"));

        PageElement dynamic = new PageElement(() -> mock(Locator.class),
                "role=TEXTBOX[nls:app.nls.json#username] [via:getByRole(name:Pattern,nls)]", bp);
        String s = dynamic.toString();
        assertTrue("动态元素 toString 须标注 {dynamic}", s.contains("{dynamic}"));
        assertTrue("toString 须含 via:getByRole 策略", s.contains("[via:getByRole(name:Pattern,nls)]"));

        PageElement framed = new PageElement("#username", bp, List.of("iframe#a", "iframe#b"));
        assertTrue("iframe 元素 toString 须标注 frame 路径",
                framed.toString().contains("{frame:iframe#iframe#a>iframe#iframe#b}")
                        || framed.toString().contains("{frame:"));
    }

    @Test
    public void count_failureCarriesFullLocatorDescription() {
        BasePage bp = bp();
        Locator bad = mock(Locator.class);
        when(bad.count()).thenThrow(new RuntimeException("locator unresolved"));
        PageElement el = new PageElement(() -> bad, "role=BUTTON[name:Submit] [via:getByRole(name:String)]", bp);
        try {
            el.count();
            fail("count 定位失败应抛异常");
        } catch (ElementOperationException e) {
            assertTrue("异常须带 via:getByRole 描述", e.getMessage().contains("[via:getByRole(name:String)]"));
            assertTrue("异常须带底层原因", e.getMessage().contains("locator unresolved"));
            assertTrue("异常 selector 须为完整 describe", e.getSelector().contains("{dynamic}"));
        }
    }
}
