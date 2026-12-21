package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

/**
 * WebSocket mock 生命周期 SPI（核心层声明、路由层实现）。
 *
 * <p>存在的意义与 {@link RouteLifecycle} 相同：web 层不依赖 route 模块，只在场景/Context 收尾时
 * 调用本 SPI；路由模块在 classpath 上时才由 {@link WebSocketLifecycleRegistry} 懒加载具体实现。
 * 公开签名只使用 {@code Object} 承载 Context，不引入 Playwright 类型。</p>
 */
public interface WebSocketLifecycle {

    /** 把指定 Context 的 WebSocket 证据冲刷到报告桥。 */
    default void flushContext(Object context) {
    }

    /** 逻辑注销指定 Context 的全部 mock，并在清理前冲刷证据。 */
    default void clearContext(Object context) {
    }
}
