package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.element.PageElement;
import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 页面能力 API 边界契约：新增的语义入口公开签名不得出现 {@code com.microsoft.playwright.*} 类型。
 *
 * <p>旧门面（如 {@code BasePage.getPage()} / {@code byRole()}）受历史兼容约束仍暴露 Playwright 类型，
 * 本守卫只覆盖本批新增入口与两个新工具类，避免"新代码继续泄漏原生对象"。
 */
public class PageApiBoundaryContractTest {

    private static final String PLAYWRIGHT_PACKAGE = "com.microsoft.playwright";

    private static void assertFrameworkType(Class<?> type, Method method) {
        Class<?> current = type;
        while (current.isArray()) {
            current = current.getComponentType();
        }
        assertFalse(method + " 泄漏 Playwright 类型: " + current.getName(),
                current.getName().startsWith(PLAYWRIGHT_PACKAGE));
    }

    private static void assertNoPlaywrightInSignature(Method method) {
        assertFrameworkType(method.getReturnType(), method);
        for (Class<?> parameter : method.getParameterTypes()) {
            assertFrameworkType(parameter, method);
        }
    }

    private static void assertDeclaredMethodsAreFrameworkOnly(Class<?> owner) {
        boolean hasPublicMethod = false;
        for (Method method : owner.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            hasPublicMethod = true;
            assertNoPlaywrightInSignature(method);
        }
        assertTrue(owner + " 必须有公开方法（防止扫描根/类名写错而空跑）", hasPublicMethod);
    }

    private static void assertNewEntryIsFrameworkOnly(Class<?> owner, String name) {
        boolean found = false;
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getName().equals(name) && Modifier.isPublic(method.getModifiers())) {
                found = true;
                assertNoPlaywrightInSignature(method);
            }
        }
        assertTrue(owner.getSimpleName() + "." + name + " 未找到", found);
    }

    @Test
    public void newEngineUtilitiesDoNotLeakPlaywrightTypes() {
        assertDeclaredMethodsAreFrameworkOnly(PageClock.class);
        assertDeclaredMethodsAreFrameworkOnly(BrowserStorage.class);
    }

    @Test
    public void newBasePageEntriesDoNotLeakPlaywrightTypes() {
        String[] names = {
                "clockInstall", "clockPauseAt", "clockFastForward", "clockRunFor",
                "clockSetFixedTime", "clockSetSystemTime", "clockResume", "isClockInstalled",
                "getLocalStorageItem", "setLocalStorageItem", "removeLocalStorageItem",
                "clearLocalStorage", "localStorageKeys", "containsLocalStorageItem",
                "getSessionStorageItem", "setSessionStorageItem", "removeSessionStorageItem",
                "clearSessionStorage", "sessionStorageKeys", "containsSessionStorageItem",
                "elementByRef", "aiAriaSnapshot", "assertMatchesAriaSnapshot"
        };
        for (String name : names) {
            assertNewEntryIsFrameworkOnly(BasePage.class, name);
        }
    }

    @Test
    public void newPageElementEntriesDoNotLeakPlaywrightTypes() {
        for (String name : new String[]{
                "assertMatchesAriaSnapshot", "waitForFunction", "dropData", "dropFile", "describe"}) {
            assertNewEntryIsFrameworkOnly(PageElement.class, name);
        }
    }

    @Test
    public void byRefReturnsFrameworkPageElement() throws Exception {
        Method byRef = LocatorFactory.class.getDeclaredMethod("byRef", BasePage.class, String.class);
        assertEquals(PageElement.class, byRef.getReturnType());
        assertNoPlaywrightInSignature(byRef);
    }
}
