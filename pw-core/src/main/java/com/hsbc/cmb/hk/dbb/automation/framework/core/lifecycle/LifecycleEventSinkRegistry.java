package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ServiceLoader;

/**
 * {@link LifecycleEventSink} 的运行时解析器（依赖倒置点）。
 *
 * <p>SPI 实现由 L3 模块提供；无实现时回落 no-op。解析结果惰性缓存，
 * 避免每次用例切换都重新扫描 classpath。</p>
 */
public final class LifecycleEventSinkRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleEventSinkRegistry.class);

    private static volatile LifecycleEventSink instance;

    private LifecycleEventSinkRegistry() {
    }

    public static LifecycleEventSink get() {
        LifecycleEventSink sink = instance;
        if (sink == null) {
            synchronized (LifecycleEventSinkRegistry.class) {
                sink = instance;
                if (sink == null) {
                    sink = resolve();
                    instance = sink;
                }
            }
        }
        return sink;
    }

    private static LifecycleEventSink resolve() {
        try {
            for (LifecycleEventSink candidate : ServiceLoader.load(LifecycleEventSink.class)) {
                return candidate;
            }
        } catch (Throwable t) {
            LOGGER.warn("LifecycleEventSink SPI resolution failed; falling back to no-op: {}", t.toString());
        }
        return new LifecycleEventSink() {
        };
    }

    /** 测试 / 装配入口；{@code null} 复位为重新按 SPI 解析。 */
    public static void install(LifecycleEventSink sink) {
        synchronized (LifecycleEventSinkRegistry.class) {
            instance = sink;
        }
    }
}
