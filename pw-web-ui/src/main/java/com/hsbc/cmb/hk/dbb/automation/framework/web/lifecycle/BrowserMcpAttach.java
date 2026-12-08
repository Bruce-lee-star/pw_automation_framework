package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.BindResult;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 浏览器级 MCP attach 门面：把框架当前 {@link Browser} 暴露给外部 Playwright/MCP 客户端。
 *
 * <p><b>边界</b>：本类对应 Playwright {@code Browser.bind()}（v1.59+，1.65.1 可用），把浏览器
 * 绑定到命名管道或 WebSocket，外部客户端通过返回的 {@code endpoint} 连接。它<b>不是</b>页面内
 * {@code page.webmcp()} 工具（见 {@code ManagedBasePage.webMcpTools}），也<b>不是</b>
 * {@code pw-agent-analysis} 的 stdio MCP 桥。三条链路各自独立，不得互相替代。</p>
 *
 * <p><b>策略</b>：配置开关默认关闭；开启后由 {@link BrowserMcpAttachLifecycle} 在 Browser 创建/关闭时
 * 自动 attach/detach，也可由调用方显式 attach。每个 Browser 只允许一个活动绑定，重复绑定直接失败
 * 而不是静默覆盖；{@link #unbind()} 幂等，解绑后清除状态。绑定状态以 {@link WeakHashMap} 按键，
 * 不阻止 Browser 回收，也不跨线程共享可变实例。</p>
 */
public final class BrowserMcpAttach {

    /** 一次成功 attach 的可观测结果；{@code endpoint} 为 Playwright 返回的原始端点。 */
    public record BrowserMcpBinding(String title, String endpoint) {
    }

    private static final Map<Browser, BrowserMcpBinding> BINDINGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * 绑定中的占位与并发解绑意图。二者都受 {@link #BINDINGS} 监视器保护：
     * 原生 {@code browser.bind()} 可能耗时数百毫秒，不能持锁执行，否则会阻塞所有 attach 查询；
     * 但两个线程同时 bind 同一个 Browser 又必须被挡住，所以先用占位集合做两阶段提交。
     */
    private static final Set<Browser> BINDING_IN_PROGRESS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Browser> UNBIND_REQUESTED =
            Collections.newSetFromMap(new WeakHashMap<>());
    /** 正在撤销“被并发 unbind 打断”的原生绑定的 Browser：期间不得开始新的 bind。 */
    private static final Set<Browser> ABORTING =
            Collections.newSetFromMap(new WeakHashMap<>());

    /** 生命周期协作者使用的绑定通道；把静态门面转换为可注入依赖。 */
    static final BrowserMcpBinder BINDER = new BrowserMcpBinder() {
        @Override
        public BrowserMcpBinding bind(Browser browser, String title, Browser.BindOptions options) {
            return BrowserMcpAttach.bind(browser, title, options);
        }

        @Override
        public void unbind(Browser browser) {
            BrowserMcpAttach.unbind(browser);
        }
    };

    private BrowserMcpAttach() {
    }

    /** 用当前 Browser 绑定默认命名管道（无 host/port，仅限本机客户端）。 */
    public static BrowserMcpBinding bind(String title) {
        return bind(title, null);
    }

    /** 用当前 Browser 绑定；{@code options} 可为 null（命名管道）。 */
    public static BrowserMcpBinding bind(String title, Browser.BindOptions options) {
        return bind(PlaywrightManager.getBrowser(), title, options);
    }

    /**
     * 可测接缝：对给定 Browser 执行绑定。
     *
     * @throws IllegalStateException Browser 未初始化、已断开或已经绑定
     * @throws IllegalArgumentException title 为空白，或 port 超出 0..65535
     */
    static BrowserMcpBinding bind(Browser browser, String title, Browser.BindOptions options) {
        requireLiveBrowser(browser);
        String normalizedTitle = requireTitle(title);
        Browser.BindOptions copied = copyOptions(options);
        synchronized (BINDINGS) {
            if (BINDINGS.containsKey(browser) || BINDING_IN_PROGRESS.contains(browser)
                    || ABORTING.contains(browser)) {
                throw new IllegalStateException("Browser is already attached to MCP; unbind first");
            }
            BINDING_IN_PROGRESS.add(browser);
        }
        BindResult result;
        try {
            //  原生调用在锁外：bind 会与驱动握手，可能阻塞；持锁会让所有 isBound/currentBinding 排队。
            result = browser.bind(normalizedTitle, copied);
        } catch (RuntimeException | Error e) {
            synchronized (BINDINGS) {
                BINDING_IN_PROGRESS.remove(browser);
                //  bind 原生调用失败时，期间接收到的 unbind 意图也必须一并清掉：否则下一次
                //  正常 bind 会在提交段误读这个残留标记，把自己判成 aborted 并撤销。
                UNBIND_REQUESTED.remove(browser);
            }
            throw e;
        }
        BrowserMcpBinding binding = new BrowserMcpBinding(
                normalizedTitle, result == null ? null : result.endpoint);
        boolean aborted;
        synchronized (BINDINGS) {
            BINDING_IN_PROGRESS.remove(browser);
            aborted = UNBIND_REQUESTED.remove(browser);
            if (aborted) {
                //  撤销期间继续占位：否则新的 bind 可能在 unbind 尚未返回时又绑上去。
                ABORTING.add(browser);
            } else {
                BINDINGS.put(browser, binding);
            }
        }
        if (aborted) {
            //  绑定期间到达的 unbind 优先：把刚建立的原生绑定撤销，调用方得到明确失败而不是“幽灵绑定”。
            try {
                if (browser.isConnected()) {
                    browser.unbind();
                }
            } catch (RuntimeException e) {
                throw new IllegalStateException("bind aborted by concurrent unbind; cleanup failed", e);
            } finally {
                synchronized (BINDINGS) {
                    ABORTING.remove(browser);
                }
            }
            throw new IllegalStateException("bind aborted by concurrent unbind");
        }
        return binding;
    }

    /** 解绑当前 Browser；无活动绑定或 Browser 不可用时为 no-op。 */
    public static void unbind() {
        Browser browser = PlaywrightManager.getBrowser();
        if (browser != null) {
            unbind(browser);
        }
    }

    /** 可测接缝：解绑给定 Browser，幂等。 */
    static void unbind(Browser browser) {
        if (browser == null) {
            return;
        }
        synchronized (BINDINGS) {
            if (BINDING_IN_PROGRESS.contains(browser)) {
                //  绑定尚未提交：登记解绑意图，由 bind 的提交段撤销原生绑定。
                UNBIND_REQUESTED.add(browser);
                return;
            }
            if (!BINDINGS.containsKey(browser)) {
                return;
            }
        }
        //  原生解绑在锁外：unbind 也可能阻塞，不能挡住其他 Browser 的 attach 查询。
        try {
            if (browser.isConnected()) {
                browser.unbind();
            }
        } finally {
            synchronized (BINDINGS) {
                BINDINGS.remove(browser);
            }
        }
    }

    /** 当前 Browser 是否有活动绑定。 */
    public static boolean isBound() {
        Browser browser = PlaywrightManager.getBrowser();
        return browser != null && isBound(browser);
    }

    /** 当前 Browser 的绑定信息；未绑定返回 {@code null}。 */
    public static BrowserMcpBinding currentBinding() {
        Browser browser = PlaywrightManager.getBrowser();
        return browser == null ? null : currentBinding(browser);
    }

    static boolean isBound(Browser browser) {
        synchronized (BINDINGS) {
            return browser != null && BINDINGS.containsKey(browser);
        }
    }

    static BrowserMcpBinding currentBinding(Browser browser) {
        synchronized (BINDINGS) {
            return browser == null ? null : BINDINGS.get(browser);
        }
    }

    private static void requireLiveBrowser(Browser browser) {
        if (browser == null) {
            throw new IllegalStateException("Cannot attach MCP without a live browser");
        }
        if (!browser.isConnected()) {
            throw new IllegalStateException("Cannot attach MCP to a disconnected browser");
        }
    }

    private static String requireTitle(String title) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("MCP attach title must not be blank");
        }
        return title.trim();
    }

    /** 复制可变 options，避免调用方在 bind 后修改入参导致端点语义漂移。 */
    private static Browser.BindOptions copyOptions(Browser.BindOptions options) {
        if (options == null) {
            return null;
        }
        Browser.BindOptions copy = new Browser.BindOptions();
        if (options.host != null && !options.host.isBlank()) {
            copy.setHost(options.host.trim());
        }
        if (options.port != null) {
            int port = options.port;
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("MCP attach port out of range: " + port);
            }
            copy.setPort(port);
        }
        if (options.workspaceDir != null && !options.workspaceDir.isBlank()) {
            copy.setWorkspaceDir(options.workspaceDir.trim());
        }
        return copy;
    }
}
