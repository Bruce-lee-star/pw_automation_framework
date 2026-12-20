package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;

/**
 * MCP 靶场会话的最小关闭器：只关闭本次 acquire 持有的 context 与 browser。
 *
 * <p>这里<b>不得</b>复制业务 {@code PlaywrightContextManager#closeContext} 的
 * route 清理、trace 落盘、video 挂报告、outcome 解绑等收尾；那些是业务上下文生命周期，
 * 不属于 MCP 靶场。MCP 的关闭顺序必须服从 worker / cleanup 的票据门闩，不能在
 * dispatch 线程上对活跃 page 并发调用。</p>
 */
public final class PlaywrightSessionCloser {

    private PlaywrightSessionCloser() {
    }

    /** 关闭顺序固定为 context → browser；两者都属于本次会话，不触碰其它会话。 */
    public static void close(BrowserContext context, Browser browser) {
        CloseGuard.closeQuietly("broker-context", context);
        CloseGuard.closeQuietly("broker-browser", browser);
    }
}
