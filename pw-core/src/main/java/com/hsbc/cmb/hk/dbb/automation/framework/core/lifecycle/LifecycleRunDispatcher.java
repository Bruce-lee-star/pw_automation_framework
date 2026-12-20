package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * L2 run 级生命周期唯一入口：把「一轮测试」的开始/结束一次通知给消费层。
 *
 * <p>Cucumber 插件与 JUnit4/JUnit5/TestNG 适配器都经这里开跑/收跑。嵌套或混合引擎用深度计数
 * 合并：只有最外层开始才真正通知，最外层结束才真正收口，避免聚合报告被中途清空或提前渲染。</p>
 */
public final class LifecycleRunDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleRunDispatcher.class);
    private static final AtomicInteger DEPTH = new AtomicInteger();
    private static volatile RunIdentity IDENTITY;

    private LifecycleRunDispatcher() {
    }

    /** 开始一轮测试；重复/嵌套调用只增加深度。 */
    public static void startRun(CaseKind kind, String engine) {
        Objects.requireNonNull(kind, "kind must not be null");
        if (DEPTH.getAndIncrement() == 0) {
            RunIdentity identity = new RunIdentity(kind, engine == null ? "" : engine);
            IDENTITY = identity;
            try {
                LifecycleRunSinkRegistry.get().runStarted(identity.kind(), identity.engine());
            } catch (Throwable t) {
                LOGGER.warn("L2 runStarted sink failed for {}/{}: {}",
                        identity.kind(), identity.engine(), t.toString());
            }
        }
    }

    /** 结束一轮测试；只有最外层退出才通知消费层。 */
    public static void finishRun() {
        int previous = DEPTH.getAndUpdate(current -> current == 0 ? 0 : current - 1);
        if (previous == 0) {
            LOGGER.warn("L2 finishRun ignored: no active run");
            return;
        }
        if (DEPTH.get() > 0) {
            return;
        }
        RunIdentity identity = IDENTITY;
        try {
            LifecycleRunSinkRegistry.get().runFinished();
        } catch (Throwable t) {
            LOGGER.warn("L2 runFinished sink failed: {}", t.toString());
        } finally {
            IDENTITY = null;
        }
    }

    /** 当前是否处于一轮测试中。 */
    public static boolean isActive() {
        return DEPTH.get() > 0;
    }

    /** 当前 run 的声明身份；未开跑返回 {@code null}。 */
    public static RunIdentity currentIdentity() {
        return IDENTITY;
    }

    /** 仅供测试复位嵌套深度，生产代码不得调用。 */
    public static void resetForTest() {
        DEPTH.set(0);
        IDENTITY = null;
    }

    /** 本轮 run 的范式与引擎声明。 */
    public record RunIdentity(CaseKind kind, String engine) {
    }
}
