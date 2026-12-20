package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;

/**
 * Browser 级 MCP attach 的生命周期协作者。
 *
 * <p>由 Browser 创建 / 关闭 / 重启路径统一调用：创建成功后按配置条件绑定，关闭前确定性解绑。
 * 实现必须满足：默认关闭、失败只降级不中断、并行 Worker 名称唯一、不因解绑操作重建 Browser。</p>
 *
 * @apiNote framework-internal：仅供 {@code web.lifecycle.browser} 协作者使用。
 */
public interface BrowserMcpAttachLifecycle {

    /** 在 Browser 创建并登记后调用；未启用或绑定失败时静默降级。 */
    void attachIfEnabled(Browser browser, String configId);

    /** 在 Browser 关闭前调用；幂等且失败不阻断关闭流程。 */
    void detach(Browser browser);
}
