package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.microsoft.playwright.Page;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Web Storage 门面单测：验证 [area, key, value] 参数绑定、JS try/catch 降级、
 * localStorage / sessionStorage 双向语义，以及「键不拼进脚本」的注入防护。
 */
public class BrowserStorageTest {

    private BasePage bp;
    private Page page;

    @Before
    public void setUp() {
        bp = mock(BasePage.class);
        page = mock(Page.class);
        when(bp.getPage()).thenReturn(page);
        when(page.evaluate(anyString(), any(Object.class))).thenReturn(null);
    }

    @Test
    public void setValueBindsAreaKeyAndValueWithoutInterpolatingScript() {
        String key = "a\"b\\c";
        String value = "';alert(1);//";

        BrowserStorage.setLocalStorageItem(bp, key, value);

        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        verify(page).evaluate(script.capture(), args.capture());
        assertEquals(Arrays.asList("local", key, value), args.getValue());
        assertTrue(script.getValue().contains("try"));
        assertTrue(script.getValue().contains("localStorage"));
        assertFalse("key/value 绝不能拼进 JS 源码", script.getValue().contains(key));
        assertFalse(script.getValue().contains(value));
    }

    @Test
    public void getReturnsStringAndDegradesToNullOnSecurityError() {
        when(page.evaluate(anyString(), any(Object.class))).thenReturn("stored", (Object) null);

        assertEquals("stored", BrowserStorage.getLocalStorageItem(bp, "k"));
        assertNull("SecurityError/跨域时读取降级为空", BrowserStorage.getLocalStorageItem(bp, "k"));

        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        verify(page, org.mockito.Mockito.times(2)).evaluate(anyString(), args.capture());
        assertEquals("local", ((List<?>) args.getAllValues().get(0)).get(0));
        assertEquals("k", ((List<?>) args.getAllValues().get(0)).get(1));
        assertEquals("", ((List<?>) args.getAllValues().get(0)).get(2));
    }

    @Test
    public void keysNormalizesBrowserResultAndSecurityErrorFallback() {
        when(page.evaluate(anyString(), any(Object.class)))
                .thenReturn(Arrays.asList("k1", "k2"), new Object());

        assertEquals(Arrays.asList("k1", "k2"), BrowserStorage.localStorageKeys(bp));
        assertTrue("非列表返回（SecurityError 降级）应为空列表",
                BrowserStorage.localStorageKeys(bp).isEmpty());
    }

    @Test
    public void containsAndRemovalAreNoOpSafe() {
        when(page.evaluate(anyString(), any(Object.class))).thenReturn(Boolean.TRUE, false, null);

        assertTrue(BrowserStorage.containsLocalStorageItem(bp, "k"));
        assertFalse(BrowserStorage.containsLocalStorageItem(bp, "k"));
        BrowserStorage.removeLocalStorageItem(bp, "k");
        BrowserStorage.clearLocalStorage(bp);

        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        verify(page, org.mockito.Mockito.times(4)).evaluate(anyString(), args.capture());
        for (Object bound : args.getAllValues()) {
            List<?> triple = (List<?>) bound;
            assertEquals("local", triple.get(0));
            assertEquals(3, triple.size());
        }
    }

    @Test
    public void sessionStorageUsesSessionAreaForEveryOperation() {
        // 第 1 次调用是 set（返回占位），随后依次是 get / keys / contains。
        when(page.evaluate(anyString(), any(Object.class)))
                .thenReturn((Object) null, "v", Arrays.asList("s1"), Boolean.TRUE);

        BrowserStorage.setSessionStorageItem(bp, "k", "v");
        assertEquals("v", BrowserStorage.getSessionStorageItem(bp, "k"));
        assertEquals(List.of("s1"), BrowserStorage.sessionStorageKeys(bp));
        assertTrue(BrowserStorage.containsSessionStorageItem(bp, "k"));
        BrowserStorage.removeSessionStorageItem(bp, "k");
        BrowserStorage.clearSessionStorage(bp);

        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        verify(page, org.mockito.Mockito.times(6)).evaluate(anyString(), args.capture());
        for (Object bound : args.getAllValues()) {
            assertEquals("session", ((List<?>) bound).get(0));
        }
    }

    @Test
    public void nullKeyIsRejectedBeforeProtocolCall() {
        assertThrows(NullPointerException.class, () -> BrowserStorage.getLocalStorageItem(bp, null));
        verify(page, never()).evaluate(anyString(), any(Object.class));
    }
}
