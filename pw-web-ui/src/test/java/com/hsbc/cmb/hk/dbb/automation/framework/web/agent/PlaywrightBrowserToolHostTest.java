package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

/**
 * 两类会话取消隔离：run_plan 走独立 plan 靶场，取消它绝不连带关闭交互 harness.lastPage。
 *
 * <p>RouteTestBedHarness 需要真实浏览器且是 final 类，无法在单测里 spy；这里用包可见的
 * 注入构造器把两类会话的收口动作换成计数器，直接断言"谁被关、谁没被关"。</p>
 */
public class PlaywrightBrowserToolHostTest {

    @Test
    public void cancelPlanSessionClosesOnlyPlanHarness() {
        AtomicInteger interactive = new AtomicInteger();
        AtomicInteger plan = new AtomicInteger();
        PlaywrightBrowserToolHost host = new PlaywrightBrowserToolHost(
                interactive::incrementAndGet, plan::incrementAndGet);

        host.cancelPlanSession();

        assertEquals("取消 plan 必须收口 plan 靶场", 1, plan.get());
        assertEquals("取消 plan 绝不能碰交互 harness.lastPage", 0, interactive.get());
    }

    @Test
    public void cancelCurrentSessionClosesOnlyInteractiveHarness() {
        AtomicInteger interactive = new AtomicInteger();
        AtomicInteger plan = new AtomicInteger();
        PlaywrightBrowserToolHost host = new PlaywrightBrowserToolHost(
                interactive::incrementAndGet, plan::incrementAndGet);

        host.cancelCurrentSession();

        assertEquals("标准取消必须收口交互会话", 1, interactive.get());
        assertEquals("标准取消不应关闭 plan 靶场", 0, plan.get());
    }
}
