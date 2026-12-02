package com.hsbc.cmb.hk.dbb.automation.framework.core.concurrent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 框架平台线程的<b>唯一创建出口</b>：线程角色、优先级、daemon 属性、命名与未捕获异常处理在此一处固化。
 *
 * <p><b>为什么必须收口</b>：此前 {@code route-delay}、{@code route-driver}、{@code async-pool}
 * 三处各自手写 {@link ThreadFactory}，其中<b>承担毫秒级截止时间</b>的线程被统一设为
 * {@code NORM_PRIORITY - 1}。该降级没有任何设计记录（可追溯到的只有批量重构/存档提交），
 * 却制造了可复现的现象：CPU 争用时这些线程的唤醒被拖后（现场 {@code queue=<1>: -135ms}
 * 而 worker 仍停在 {@code awaitNanos}），"到点未执行"被误判成语义缺陷。</p>
 *
 * <p><b>不可动摇的规则</b>：Java 线程优先级不是可靠的调度杠杆 —— Linux 上基本被忽略，
 * Windows 上会映射为真实 base priority，低于 normal 的线程在 normal 线程可运行时排到队尾。
 * 因此<b>降级只能是显式选择</b>（{@link Role#BEST_EFFORT}）；凡承担截止时间、定时或驱动协议调用的
 * 线程一律 {@link Role#LATENCY_CRITICAL}。该规则由源码层守卫测试（{@code ThreadPolicyScan}）强制：
 * 除本类外，生产代码不得再直接调用 {@code Thread#setPriority}。</p>
 *
 * <p><b>@apiNote framework-internal（{@code core} 内部设施，非公开契约）</b>。</p>
 */
public final class FrameworkThreads {

    private static final Logger LOGGER = LoggerFactory.getLogger(FrameworkThreads.class);

    private FrameworkThreads() {
    }

    /**
     * 线程角色：表达"这个线程是否承载截止时间"，而不是表达业务模块。
     *
     * <p>新增线程时必须先选角色再写代码 —— 选错角色是本类唯一可能引入的缺陷。</p>
     */
    public enum Role {

        /**
         * 承载截止时间：延迟/轮询调度、超时裁决、驱动协议调用、周期巡检。
         *
         * <p>恒为 {@link Thread#NORM_PRIORITY}。<b>永不允许降级</b>：降级会让"到点必须执行"
         * 变成"CPU 空闲时才执行"，而调用方（含测试）依赖的正是截止时间语义。</p>
         */
        LATENCY_CRITICAL(Thread.NORM_PRIORITY),

        /**
         * 尽力而为的后台池：无截止时间契约、可被让路。
         *
         * <p>唯一会把优先级降到 {@code NORM_PRIORITY - 1} 的角色。仅当该池的任务
         * <b>不承担</b>任何"必须按时完成"的语义时才可使用；一旦任务里有定时/超时/协议调用，
         * 就应改用 {@link #LATENCY_CRITICAL}。</p>
         */
        BEST_EFFORT(Thread.NORM_PRIORITY - 1),

        /**
         * 诊断设施（看门狗/采样器）：优先级与 {@link #LATENCY_CRITICAL} 相同。
         *
         * <p>刻意不降级：被饿死的看门狗无法在窗口内抓取线程栈，诊断价值归零。</p>
         */
        DIAGNOSTIC(Thread.NORM_PRIORITY);

        private final int priority;

        Role(int priority) {
            this.priority = priority;
        }

        /** 该角色对应的 Java 线程优先级（同时是策略的唯一真值来源）。 */
        public int priority() {
            return priority;
        }
    }

    /**
     * 固定名称的线程工厂（同一池内所有线程共用一个名字，便于按名字抓栈/过滤噪音）。
     *
     * @param name 完整线程名（如 {@code async-pool}、{@code route-sweep-3}）
     * @param role 角色，决定优先级
     * @return 线程工厂
     */
    public static ThreadFactory factory(String name, Role role) {
        requireName(name);
        Objects.requireNonNull(role, "role");
        return body -> newThread(name, body, role);
    }

    /**
     * 自增序号命名的线程工厂：产出 {@code <prefix>-1}、{@code <prefix>-2}……
     *
     * @param prefix 名称前缀（如 {@code route-delay}）
     * @param role   角色，决定优先级
     * @return 线程工厂
     */
    public static ThreadFactory sequenced(String prefix, Role role) {
        requireName(prefix);
        Objects.requireNonNull(role, "role");
        AtomicInteger seq = new AtomicInteger(0);
        return body -> newThread(prefix + "-" + seq.incrementAndGet(), body, role);
    }

    /**
     * 创建单个框架线程：一律 daemon（框架线程绝不阻止 JVM 退出），并按角色定优先级。
     *
     * <p>统一挂 {@link Thread.UncaughtExceptionHandler}：默认处理器只把栈打到 stderr，
     * 而框架的日志出口是 SLF4J；线程静默死亡会让上层只看到"任务没执行"。</p>
     *
     * @param name 线程名
     * @param body 线程体
     * @param role 角色
     * @return 未启动的线程
     */
    public static Thread newThread(String name, Runnable body, Role role) {
        requireName(name);
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(role, "role");
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.setPriority(role.priority());
        thread.setUncaughtExceptionHandler((failed, error) -> LOGGER.error(
                "[Threads] uncaught exception on '{}' (role={})", failed.getName(), role, error));
        return thread;
    }

    private static void requireName(String name) {
        if (name == null || name.isBlank() || name.endsWith("-")) {
            throw new IllegalArgumentException("thread name must be non-blank and not end with '-': " + name);
        }
    }
}
