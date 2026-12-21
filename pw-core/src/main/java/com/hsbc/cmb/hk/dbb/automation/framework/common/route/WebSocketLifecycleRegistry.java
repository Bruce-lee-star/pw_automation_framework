package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WebSocket mock 生命周期注册表（核心层）。
 *
 * <p>与 {@link RouteLifecycleRegistry} 同构：懒加载路由模块实现，避免 {@code web → route} 编译依赖；
 * 模块缺失时返回 no-op 实现，调用方无需判空。</p>
 */
public final class WebSocketLifecycleRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketLifecycleRegistry.class);

    private static final String ROUTE_MODULE_IMPL =
            "com.hsbc.cmb.hk.dbb.automation.framework.route.lifecycle.WebSocketLifecycleImpl";

    private static final WebSocketLifecycle NOOP = new WebSocketLifecycle() {
    };

    private static volatile WebSocketLifecycle instance;
    private static volatile boolean implLoaded;

    private WebSocketLifecycleRegistry() {
    }

    /** 注册实现（null 表示清除，测试收尾用）。 */
    public static void register(WebSocketLifecycle impl) {
        instance = impl;
    }

    /** 永不返回 null：路由模块不可用时返回 no-op。 */
    public static WebSocketLifecycle get() {
        ensureRouteModuleLoaded();
        WebSocketLifecycle current = instance;
        return current == null ? NOOP : current;
    }

    private static void ensureRouteModuleLoaded() {
        if (implLoaded) {
            return;
        }
        synchronized (WebSocketLifecycleRegistry.class) {
            if (implLoaded) {
                return;
            }
            try {
                Class.forName(ROUTE_MODULE_IMPL);
            } catch (Exception | LinkageError e) {
                LOGGER.debug("[WebSocketLifecycleRegistry] route module not available: {}", e.toString());
            }
            implLoaded = true;
        }
    }
}
