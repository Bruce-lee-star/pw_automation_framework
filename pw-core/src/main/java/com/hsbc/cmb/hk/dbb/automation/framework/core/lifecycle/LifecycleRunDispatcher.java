package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * L2 run 级生命周期唯一入口：把「一轮测试」的开始/结束一次通知给消费层。
 *
 * <p>Cucumber 插件与 JUnit4/JUnit5/TestNG 适配器都经这里开跑/收跑。嵌套或混合引擎以 run 栈
 * 记录层级：只有最外层开始才真正通知 runStarted，最外层结束才真正收口；内层声明不同身份时
 * 提升为实际引擎（如 JUnit Platform 内的 Cucumber engine），并通知 sink 更新身份，避免 BDD
 * 互斥门控仍按外层 TDD 判定。整个状态机由同一把锁保护，消除 check-then-act 竞态。</p>
 */
public final class LifecycleRunDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleRunDispatcher.class);
    private static final Object LOCK = new Object();
    private static final Deque<RunIdentity> RUNS = new ArrayDeque<>();
    private static volatile RunIdentity IDENTITY;

    private LifecycleRunDispatcher() {
    }

    /** 开始一轮测试；重复/嵌套调用只增加深度，内层更具体的身份会提升为当前 run 身份。 */
    public static void startRun(CaseKind kind, String engine) {
        Objects.requireNonNull(kind, "kind must not be null");
        RunIdentity identity = new RunIdentity(kind, engine == null ? "" : engine);
        Runnable notification;
        synchronized (LOCK) {
            boolean outermost = RUNS.isEmpty();
            RUNS.push(identity);
            if (outermost) {
                IDENTITY = identity;
                notification = () -> notifyRunStarted(identity);
            } else if (!identity.equals(IDENTITY)) {
                // 内层引擎更接近真正执行者：提升身份并让 sink 更新，但不再重复开跑。
                IDENTITY = identity;
                notification = () -> notifyIdentityChanged(identity);
            } else {
                notification = null;
            }
        }
        if (notification != null) {
            notification.run();
        }
    }

    /** 结束一轮测试；只有最外层退出才通知消费层。 */
    public static void finishRun() {
        Runnable notification;
        synchronized (LOCK) {
            if (RUNS.isEmpty()) {
                LOGGER.warn("L2 finishRun ignored: no active run");
                return;
            }
            RUNS.pop();
            if (!RUNS.isEmpty()) {
                // 已提升的实际引擎身份保留到最外层收口，避免内层结束后门控回退到外层 TDD。
                return;
            }
            IDENTITY = null;
            notification = LifecycleRunDispatcher::notifyRunFinished;
        }
        notification.run();
    }

    /** 当前是否处于一轮测试中。 */
    public static boolean isActive() {
        synchronized (LOCK) {
            return !RUNS.isEmpty();
        }
    }

    /** 当前 run 的声明身份（含内层提升）；未开跑返回 {@code null}。 */
    public static RunIdentity currentIdentity() {
        return IDENTITY;
    }

    /** 仅供测试复位嵌套深度，生产代码不得调用。 */
    public static void resetForTest() {
        synchronized (LOCK) {
            RUNS.clear();
            IDENTITY = null;
        }
    }

    private static void notifyRunStarted(RunIdentity identity) {
        try {
            LifecycleRunSinkRegistry.get().runStarted(identity.kind(), identity.engine());
        } catch (Throwable t) {
            LOGGER.warn("L2 runStarted sink failed for {}/{}: {}",
                    identity.kind(), identity.engine(), t.toString());
        }
    }

    private static void notifyIdentityChanged(RunIdentity identity) {
        try {
            LifecycleRunSinkRegistry.get().runIdentityChanged(identity.kind(), identity.engine());
        } catch (Throwable t) {
            LOGGER.warn("L2 runIdentityChanged sink failed for {}/{}: {}",
                    identity.kind(), identity.engine(), t.toString());
        }
    }

    private static void notifyRunFinished() {
        try {
            LifecycleRunSinkRegistry.get().runFinished();
        } catch (Throwable t) {
            LOGGER.warn("L2 runFinished sink failed: {}", t.toString());
        }
    }

    /** 本轮 run 的范式与引擎声明。 */
    public record RunIdentity(CaseKind kind, String engine) {
    }
}
