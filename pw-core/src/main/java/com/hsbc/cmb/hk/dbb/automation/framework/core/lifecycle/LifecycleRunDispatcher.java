package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L2 run 级生命周期唯一入口：把「一轮测试」的开始/结束一次通知给消费层。
 *
 * <p>Cucumber 插件与 JUnit4/JUnit5/TestNG 适配器都经这里开跑/收跑。嵌套或混合引擎以 run 栈
 * 记录层级：只有最外层开始才真正通知 runStarted，最外层结束才真正收口；内层声明不同身份时
 * 提升为实际引擎（如 JUnit Platform 内的 Cucumber engine）并通知 sink 更新身份，内层结束
 * 再恢复上一层身份并通知 sink。状态更新与 sink 通知在同一把锁内串行，start/finish 交错
 * 不会让回调乱序或让旧 run 收口到后来者；token 由最外层单调递增并随同轮通知透传。</p>
 */
public final class LifecycleRunDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleRunDispatcher.class);
    private static final Object LOCK = new Object();
    private static final Deque<ActiveRun> RUNS = new ArrayDeque<>();
    private static final AtomicLong NEXT_TOKEN = new AtomicLong();
    private static volatile RunIdentity IDENTITY;

    private LifecycleRunDispatcher() {
    }

    /** 开始一轮测试；重复/嵌套调用只增加深度，内层更具体的身份会提升为当前 run 身份。 */
    public static void startRun(CaseKind kind, String engine) {
        Objects.requireNonNull(kind, "kind must not be null");
        RunIdentity identity = new RunIdentity(kind, engine == null ? "" : engine);
        synchronized (LOCK) {
            ActiveRun previous = RUNS.peek();
            boolean outermost = previous == null;
            long token = outermost ? NEXT_TOKEN.incrementAndGet() : previous.token();
            RUNS.push(new ActiveRun(identity, token));
            IDENTITY = identity;
            if (outermost) {
                notifyRunStarted(token, identity);
            } else if (!identity.equals(previous.identity())) {
                // 内层引擎更接近真正执行者：提升身份并让 sink 更新，但不再重复开跑。
                notifyIdentityChanged(token, identity);
            }
        }
    }

    /** 结束一轮测试；只有最外层退出才通知消费层，内层退出恢复上一层身份。 */
    public static void finishRun() {
        synchronized (LOCK) {
            if (RUNS.isEmpty()) {
                LOGGER.warn("L2 finishRun ignored: no active run");
                return;
            }
            ActiveRun finished = RUNS.pop();
            ActiveRun restored = RUNS.peek();
            if (restored == null) {
                IDENTITY = null;
                notifyRunFinished(finished.token());
            } else {
                IDENTITY = restored.identity();
                if (!restored.identity().equals(finished.identity())) {
                    // 内层身份退出后必须恢复上一层，避免同 launcher 后续 engine 误判。
                    notifyIdentityChanged(restored.token(), restored.identity());
                }
            }
        }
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

    private static void notifyRunStarted(long token, RunIdentity identity) {
        try {
            LifecycleRunSinkRegistry.get().runStarted(token, identity.kind(), identity.engine());
        } catch (Throwable t) {
            LOGGER.warn("L2 runStarted sink failed for token {}/{}/{}: {}",
                    token, identity.kind(), identity.engine(), t.toString());
        }
    }

    private static void notifyIdentityChanged(long token, RunIdentity identity) {
        try {
            LifecycleRunSinkRegistry.get().runIdentityChanged(token, identity.kind(), identity.engine());
        } catch (Throwable t) {
            LOGGER.warn("L2 runIdentityChanged sink failed for token {}/{}/{}: {}",
                    token, identity.kind(), identity.engine(), t.toString());
        }
    }

    private static void notifyRunFinished(long token) {
        try {
            LifecycleRunSinkRegistry.get().runFinished(token);
        } catch (Throwable t) {
            LOGGER.warn("L2 runFinished sink failed for token {}: {}", token, t.toString());
        }
    }

    private record ActiveRun(RunIdentity identity, long token) {
    }

    /** 本轮 run 的范式与引擎声明。 */
    public record RunIdentity(CaseKind kind, String engine) {
    }
}
