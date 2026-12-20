package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;

/**
 * {@link BrowserMcpAttach} 的可替换绑定通道。
 *
 * <p>生命周期协作者只依赖本接口，测试可注入替身验证 bind/unbind 时机，无需真实 Playwright 连接。
 * {@code BrowserMcpAttach.BINDER} 是唯一生产实现，直接委托给门面的包级可测接缝。</p>
 */
interface BrowserMcpBinder {

    /** 对指定 Browser 执行绑定，返回端点信息。 */
    BrowserMcpAttach.BrowserMcpBinding bind(Browser browser, String title, Browser.BindOptions options);

    /** 解绑指定 Browser；幂等。 */
    void unbind(Browser browser);
}
