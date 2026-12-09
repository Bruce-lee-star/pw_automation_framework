package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import org.junit.Test;

import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PageElementList} 尺寸与可见元素入口测试（mock，无浏览器）。
 *
 * <p>契约：{@code size()} 是即时可见元素数量查询，不含隐式等待；隐藏元素不返回。
 * {@code first()/last()} 只返回可见元素；{@code parallelStream()} 明确不支持。</p>
 */
public class PageElementListSizeTest {

    private static PageElementList listOver(Locator base) {
        return new PageElementList((Supplier<Locator>) () -> base, "continue-list", mock(BasePage.class));
    }

    @Test
    public void size_countsVisibleOnly_withoutWait() {
        Locator base = mock(Locator.class);
        Locator visible = mock(Locator.class);
        when(base.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(2);
        when(base.count()).thenReturn(3);

        assertEquals("size() 只计可见元素，隐藏项不返回", 2, listOver(base).size());
        verify(base).visible();
        verify(visible).count();
        verify(base, never()).count();
        verify(base, never()).filter(any(Locator.FilterOptions.class));
    }

    @Test
    public void first_returnsVisibleElement() {
        Locator base = mock(Locator.class);
        Locator visible = mock(Locator.class);
        when(base.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(1);
        when(visible.first()).thenReturn(mock(Locator.class));

        assertNotNull(listOver(base).first());
        verify(base).visible();
    }

    @Test
    public void first_throwsWhenNoVisibleElement() {
        Locator base = mock(Locator.class);
        Locator visible = mock(Locator.class);
        when(base.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> listOver(base).first());
    }

    @Test
    public void parallelStreamIsExplicitlyUnsupported() {
        Locator base = mock(Locator.class);
        PageElementList list = listOver(base);

        assertThrows(UnsupportedOperationException.class, list::parallelStream);
    }
}
