package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.LocatorCoreScript;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.LocatorCoreScript;
import org.junit.Test;

import java.lang.reflect.Field;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 勾选态事实的「双端对称性」契约（评审 N-02 / T13）。
 *
 * <p>注入脚本（{@code codegen-inject.js}）与 CDP 自包含函数（{@code CodegenCdpNodeExtractor}）
 * 是两份独立维护的 JS：只要有一端漏了 {@code aria-checked} 兜底，
 * {@code <div role="checkbox" aria-checked="true">} 就会被读成未选中，产物动作与断言同时反向。
 * 这里不执行 JS（无浏览器），但锁住两端必须同时具备同一兜底，防止未来只改一端。
 */
public class CodegenCheckedStateContractTest {

    @Test
    public void injectedFactsReadAriaChecked() throws Exception {
        String js = LocatorCoreScript.inject();
        assertTrue("注入脚本必须提供 checkedStateOf",
                js.contains("function checkedStateOf("));
        assertTrue("注入脚本必须读取 aria-checked", js.contains("aria-checked"));
        assertTrue("factsOf 必须改用 checkedStateOf，不能回退到裸 el.checked",
                js.contains("checked: checkedStateOf(el)"));
    }

    @Test
    public void cdpFactsReadTheSameFallback() throws Exception {
        Field f = CodegenCdpNodeExtractor.class.getDeclaredField("SELF_CONTAINED_GET_INFO_FN");
        f.setAccessible(true);
        String js = (String) f.get(null);

        assertTrue("CDP 抽取函数必须提供同名的 checkedStateOf",
                js.contains("function checkedStateOf("));
        assertTrue("CDP 抽取函数必须读取 aria-checked", js.contains("aria-checked"));
        assertTrue("CDP factsOf 必须改用 checkedStateOf",
                js.contains("checked: checkedStateOf(x)"));
    }

    /**
     * 同一元素连续事件命中快照缓存时，可变状态必须重新回读。
     *
     * <p>快照缓存已从 {@code recorder.start()} 提升到模块级（hover 结算在 start() 之外），
     * 字段名随之带上 {@code __codegen} 前缀；这里锁的是「回读」这件事本身，不是字段名。
     */
    @Test
    public void sameElementCacheRefreshesMutableState() {
        String js = LocatorCoreScript.inject();
        assertTrue("缓存命中分支必须取模块级快照", js.contains("var cached = __codegenLastInfo;"));
        assertTrue("缓存命中必须回读 checked", js.contains("cached.checked = checkedStateOf(picked);"));
        assertTrue("缓存命中必须回读 selected", js.contains("cached.selected = !!(picked.selected);"));
        assertTrue("缓存命中必须回读 disabled", js.contains("cached.disabled = !!(picked.disabled);"));
        assertTrue("必须从 pickTarget(node) 读状态，label 转发时不能读 node",
                js.contains("var picked = pickTarget(node);"));
    }

    @Test
    public void pagehideDoesNotDirectlyEmitReload() {
        String js = LocatorCoreScript.inject();
        assertTrue("pagehide 只写标记", js.contains("sessionStorage.setItem(RELOAD_MARK"));
        assertTrue("只有 Navigation Timing 确认 reload 才补报", js.contains("navType === 'reload'"));
        assertFalse("不得再无条件上报 reload",
                js.contains("{ type: 'reload', url: eventUrlOf() }"));
    }

}
