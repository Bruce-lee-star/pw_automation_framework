package com.hsbc.cmb.hk.dbb.automation.framework.testsupport;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 测试用<b>虚拟时钟</b>：让"到期/超时/超龄"类语义可以被直接推到边界之后，而不必睡真实墙钟。
 *
 * <p><b>为什么要它</b>：框架里这类语义读的是 {@link FrameworkClock}。只要把时间源换成手动推进，
 * 用例就可以"把 120ms 一步跨过去"，既确定又瞬时；宿主机再忙也不会让断言变成
 * "helper 线程醒得慢"的假失败。</p>
 *
 * <p><b>用法</b>（必须关闭：Surefire 共享 JVM，残留会污染后续用例）：
 * <pre>{@code
 * ManualClock clock = new ManualClock(1_000L);
 * try (AutoCloseable ignored = clock.install()) {
 *     ...被测调用...
 *     clock.advanceMillis(120);
 *     ...断言...
 * }
 * }</pre>
 *
 * <p><b>@apiNote framework-internal（仅测试使用；经 test-jar 供各模块测试复用）</b>。</p>
 */
public final class ManualClock implements FrameworkClock.TimeSource {

    private final AtomicLong millis;
    private final AtomicLong nanos = new AtomicLong(0L);

    /**
     * @param startMillis 初始墙钟毫秒（单调纳秒从 0 起，基准值本身无意义）
     */
    public ManualClock(long startMillis) {
        this.millis = new AtomicLong(startMillis);
    }

    /** 以当前真实时间为起点（只取一次，之后完全由测试推进）。 */
    public static ManualClock startingNow() {
        return new ManualClock(FrameworkClock.currentTimeMillis());
    }

    /** 安装为框架时间源；关闭返回句柄即恢复安装前的时间源。 */
    public AutoCloseable install() {
        return FrameworkClock.installForTest(this);
    }

    /** 把时间向前推进（毫秒）：墙钟与单调钟同步前进，保持两者的差值语义一致。 */
    public void advanceMillis(long delta) {
        if (delta < 0) {
            throw new IllegalArgumentException("time can only move forward: " + delta);
        }
        millis.addAndGet(delta);
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(delta));
    }

    @Override
    public long nanoTime() {
        return nanos.get();
    }

    @Override
    public long currentTimeMillis() {
        return millis.get();
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis.get());
    }
}
