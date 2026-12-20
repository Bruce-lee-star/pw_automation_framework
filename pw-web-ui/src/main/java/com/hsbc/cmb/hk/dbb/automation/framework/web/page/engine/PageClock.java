package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ContextKey;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.microsoft.playwright.Clock;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;

/**
 * 页面时钟门面的静态工具类：把 Playwright 1.65.1 的 {@code Page.clock()} 能力收口为框架语义入口。
 *
 * <p>公开签名只使用框架类型 / JDK 类型（{@link BasePage}/{@link Instant}/{@link Duration}），
 * 不向调用方暴露 Playwright 原生 {@link Clock}。时钟在 Playwright 中是 <b>BrowserContext 级</b>的：
 * 一个 Context 内的所有 Page / iframe 共享同一时钟，故安装状态按<b>当前 case 上下文</b>记录。
 *
 * <p><b>复位语义（Playwright 1.65.1 现实约束）</b>：Clock 没有 uninstall / reset API，
 * {@code resume()} 只是恢复定时器流动，已安装的假时钟仍然存在；框架只能在 scenario / feature 收尾时
 * 通过 {@link #resetTracking()} 清掉<b>Framework 自身的标记</b>。真正的隔离依赖每 case 重建 Context
 * —— 绝不能对即将关闭的 Context 再发任何 Playwright 协议调用来"复位"。
 *
 * <p><b>时间来源</b>：默认安装时间取自 {@link FrameworkClock#instant()}（时间源码守卫约束），
 * 禁止直接读系统时钟。
 */
public final class PageClock {

    /** 本 case 是否调用过 install；ContextKey 保证按用例隔离，不跨线程串扰。 */
    private static final ContextKey<Boolean> INSTALLED_KEY =
            ContextKey.of("pageClock.installedForCurrentCase", Boolean.class);

    private PageClock() {
    }

    private static Clock clock(BasePage bp) {
        if (bp == null) {
            throw new IllegalArgumentException("BasePage must not be null when using page clock");
        }
        return bp.getPage().clock();
    }

    private static Date toDate(Instant instant) {
        return Date.from(Objects.requireNonNull(instant, "instant must not be null"));
    }

    private static long toMillis(Duration duration, String operation) {
        Objects.requireNonNull(duration, operation + " duration must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException(operation + " duration must not be negative: " + duration);
        }
        return duration.toMillis();
    }

    private static void markInstalled() {
        TestContextHolder.get().set(INSTALLED_KEY, Boolean.TRUE);
    }

    /**
     * 安装假时钟，初始时间取 {@link FrameworkClock#instant()}（框架唯一时间出口）。
     *
     * <p>用 {@code Date} 而非毫秒数下传：Playwright 的 {@code InstallOptions.setTime(Date)} 会按
     * 当前时区正确解释时间，且参数不是从 JS 字符串拼出来的。
     */
    public static void install(BasePage bp) {
        clock(bp).install(new Clock.InstallOptions().setTime(Date.from(FrameworkClock.instant())));
        markInstalled();
    }

    /** 安装假时钟并指定初始时间。 */
    public static void install(BasePage bp, Instant instant) {
        clock(bp).install(new Clock.InstallOptions().setTime(toDate(instant)));
        markInstalled();
    }

    /** 跳到指定时间并暂停；暂停后只有 runFor/fastForward/pauseAt/resume 会推进时间。 */
    public static void pauseAt(BasePage bp, Instant instant) {
        clock(bp).pauseAt(toDate(instant));
    }

    /** 向前跳跃（到期定时器最多触发一次），等价于 Playwright {@code fastForward(long millis)}。 */
    public static void fastForward(BasePage bp, Duration duration) {
        clock(bp).fastForward(toMillis(duration, "fastForward"));
    }

    /** 向前推进并逐个触发到期定时器，等价于 Playwright {@code runFor(long millis)}。 */
    public static void runFor(BasePage bp, Duration duration) {
        clock(bp).runFor(toMillis(duration, "runFor"));
    }

    /** 使 Date.now()/new Date() 恒返回指定时间，但定时器继续运行。 */
    public static void setFixedTime(BasePage bp, Instant instant) {
        clock(bp).setFixedTime(toDate(instant));
    }

    /** 修改系统时间但不触发任何定时器（用于时区/夏令时等时间漂移场景）。 */
    public static void setSystemTime(BasePage bp, Instant instant) {
        clock(bp).setSystemTime(toDate(instant));
    }

    /** 恢复定时器流动；注意这不等于卸载假时钟。 */
    public static void resume(BasePage bp) {
        clock(bp).resume();
    }

    /** 本 case 是否已通过本类安装过时钟（不查询浏览器，纯框架标记）。 */
    public static boolean isInstalledForCurrentCase() {
        return Boolean.TRUE.equals(TestContextHolder.get().get(INSTALLED_KEY));
    }

    /**
     * 只清本 case 的 Framework 安装标记，<b>不发任何 Playwright 协议调用</b>。
     *
     * <p>供 scenario / feature 收尾（Context 已关闭或即将关闭）调用；Playwright 1.65.1 的 Clock
     * 无 uninstall/reset，假时钟随 Context 销毁一起消失。
     */
    public static void resetTracking() {
        TestContextHolder.get().remove(INSTALLED_KEY);
    }
}
