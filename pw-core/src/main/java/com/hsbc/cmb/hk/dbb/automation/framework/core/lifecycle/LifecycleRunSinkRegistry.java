package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ServiceLoader;

/** {@link LifecycleRunSink} 的运行时解析器；无实现时回落 no-op。 */
public final class LifecycleRunSinkRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleRunSinkRegistry.class);

    private static volatile LifecycleRunSink instance;

    private LifecycleRunSinkRegistry() {
    }

    public static LifecycleRunSink get() {
        LifecycleRunSink sink = instance;
        if (sink == null) {
            synchronized (LifecycleRunSinkRegistry.class) {
                sink = instance;
                if (sink == null) {
                    sink = resolve();
                    instance = sink;
                }
            }
        }
        return sink;
    }

    private static LifecycleRunSink resolve() {
        try {
            for (LifecycleRunSink candidate : ServiceLoader.load(LifecycleRunSink.class)) {
                return candidate;
            }
        } catch (Throwable t) {
            LOGGER.warn("LifecycleRunSink SPI resolution failed; falling back to no-op: {}", t.toString());
        }
        return new LifecycleRunSink() {
        };
    }

    /** 测试 / 装配入口；{@code null} 复位为重新按 SPI 解析。 */
    public static void install(LifecycleRunSink sink) {
        synchronized (LifecycleRunSinkRegistry.class) {
            instance = sink;
        }
    }
}
