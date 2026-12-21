package com.hsbc.cmb.hk.dbb.automation.framework.core.time;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 框架唯一的<b>时间读取出口</b>：生产代码不直接读 {@code System}，测试可安装虚拟时间。
 *
 * <p><b>为什么需要</b>：框架里大量语义是"过了多久就算超时/过期/到期"（claim 超龄、monitor 超时、
 * 任务超时、关闭预算）。只要时间不可注入，验证这些语义就只能"睡真实墙钟 + 单次断言"，
 * 于是宿主机一忙，用例就会把"线程醒得慢"误判成"语义回归"（本仓库 2026-11-29 的抖动即此类）。
 * 把时间收口到一个可替换的 {@link TimeSource} 后，这类用例可以<b>直接把时间推到边界之后</b>，
 * 既确定又快，且不引入睡眠。</p>
 *
 * <p><b>纪律</b>：
 * <ol>
 *   <li>生产代码只允许通过本类读取当前时间；{@code System.nanoTime()} / {@code currentTimeMillis()} /
 *       {@code Instant.now()} 只允许出现在本类的 {@link #SYSTEM} 委托里（由源码形态守卫强制）；</li>
 *   <li>{@link #installForTest} 必须在 {@code finally} 或 {@code @After} 中关闭 —— Surefire 默认
 *       {@code reuseForks=true}，同一个 JVM 里残留的虚拟时间会污染后续用例。</li>
 * </ol>
 *
 * <p><b>@apiNote framework-internal</b>：{@code installForTest} 不是生产开关，不要用于业务分支。</p>
 */
public final class FrameworkClock {

    /** 时间源契约：只暴露框架实际需要的三种读数，避免把 {@code Clock} 的全部语义外泄。 */
    public interface TimeSource {

        /** 单调纳秒：用于测量时长/截止（不受系统时钟调整影响）。 */
        long nanoTime();

        /** 墙钟毫秒：用于对外的时间戳与跨进程比对。 */
        long currentTimeMillis();

        /** 墙钟瞬时：用于格式化输出。 */
        Instant instant();

        /** 本地时间：用于产物命名/可读时间戳（带默认时区，虚拟时间源无需单独实现）。 */
        default LocalDateTime localDateTime() {
            return LocalDateTime.ofInstant(instant(), ZoneId.systemDefault());
        }
    }

    /** 默认时间源：唯一允许直接读 {@code System} 的地方。 */
    private static final TimeSource SYSTEM = new TimeSource() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public Instant instant() {
            return Instant.now();
        }

        @Override
        public LocalDateTime localDateTime() {
            return LocalDateTime.now();
        }
    };

    /** JVM 进程启动时刻：用于区分本轮产物与上一轮遗留，不受可注入时钟影响。 */
    private static final long PROCESS_START_MS = ManagementFactory.getRuntimeMXBean().getStartTime();

    private static volatile TimeSource source = SYSTEM;

    private FrameworkClock() {
    }

    /** 单调纳秒（时长测量用）。 */
    public static long nanoTime() {
        return source.nanoTime();
    }

    /** 墙钟毫秒（时间戳/跨进程比对用）。 */
    public static long currentTimeMillis() {
        return source.currentTimeMillis();
    }

    /** JVM 启动时刻（固定墙钟毫秒，不受 {@link #installForTest} 影响）。 */
    public static long processStartTimeMillis() {
        return PROCESS_START_MS;
    }

    /** 墙钟瞬时（格式化输出用）。 */
    public static Instant instant() {
        return source.instant();
    }

    /** 本地时间（产物命名/可读时间戳用）。 */
    public static LocalDateTime localDateTime() {
        return source.localDateTime();
    }

    /** 当前是否使用真实时间（供守卫测试与诊断使用）。 */
    public static boolean isSystemTime() {
        return source == SYSTEM;
    }

    /**
     * 安装测试时间源；返回的句柄关闭时恢复安装前的时间源。
     *
     * <p>只恢复"自己安装过"的那一层：若期间被其它安装覆盖，关闭本句柄不会误改别人的设置。</p>
     *
     * @param replacement 虚拟时间源
     * @return 恢复句柄（必须关闭）
     */
    public static AutoCloseable installForTest(TimeSource replacement) {
        Objects.requireNonNull(replacement, "replacement");
        TimeSource previous = source;
        source = replacement;
        return () -> {
            if (source == replacement) {
                source = previous;
            }
        };
    }
}
