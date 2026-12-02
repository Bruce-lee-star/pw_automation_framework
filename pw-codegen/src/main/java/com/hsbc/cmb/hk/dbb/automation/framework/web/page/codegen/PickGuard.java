package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 拾取去重闸门：同元素「并发去重」+「失败冷却」。
 *
 * <p>为什么需要（真实运行日志证据）：
 * <ul>
 *   <li>一次拾取要走 100~200ms 的 CDP 往返，这期间同一元素的事件会<b>再次</b>通过「是否已拾取」检查
 *       （{@code matchFieldKey} 只能看到<b>已完成</b>的拾取）⇒ 同一元素被排两次，Elements 里出现
 *       {@code #2/#3}、{@code #4/#5} 这类完全重复的条目；</li>
 *   <li>拾取失败的元素不会进入已拾取列表，于是<b>每个</b>输入事件都重跑一遍 CDP：实测同一密码框在
 *       260ms 内被重试 13 次，既刷屏又拖慢拾取。</li>
 * </ul>
 *
 * <p>因此 {@link #begin} 用元素指纹抢占、{@link #finish} 释放并记录失败冷却。冷却只压高频的
 * {@code fill}；{@code click} 是用户的明确意图，始终允许重试。
 *
 * <p>线程安全：{@code begin}/{@code finish} 分别在 Playwright 派发线程与拾取执行器线程调用。
 */
final class PickGuard {

    /** 失败冷却时长：足够覆盖「连续输入」的事件爆发，又不至于让用户以为点了没反应。 */
    static final long DEFAULT_FAILURE_COOLDOWN_MS = 1_500L;

    private final long failureCooldownMs;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> failedAt = new ConcurrentHashMap<>();

    PickGuard() {
        this(DEFAULT_FAILURE_COOLDOWN_MS);
    }

    /** 可注入冷却时长的构造（单测用）。 */
    PickGuard(long failureCooldownMs) {
        this.failureCooldownMs = Math.max(0L, failureCooldownMs);
    }

    /**
     * 抢占一次拾取。
     *
     * @param fingerprint 元素指纹（{@link #fingerprint(Map)}）；{@code null} 表示无法识别，直接放行
     * @param type        动作类型（{@code click} / {@code contextmenu} / {@code dblclick} / {@code fill} …）
     * @return {@code true} 可真正执行；{@code false} 表示同元素正在拾取中或仍在失败冷却期
     */
    boolean begin(String fingerprint, String type) {
        return beginToken(fingerprint, type) != null;
    }

    /**
     * 抢占并返回本次拾取专属 token；token 明确记录是否拥有 {@code inFlight} 占位。
     *
     * <p>双击不占 inFlight（否则会被在途 click 拒绝），因此它完成时也不能释放 click 的占位。
     * 旧版 finish 按 fingerprint 无差别 remove，会让 dblclick 提前释放同元素 click 的在途标记。
     */
    Object beginToken(String fingerprint, String type) {
        if (fingerprint == null) return new Token(null, false);
        if ("dblclick".equals(type)) return new Token(fingerprint, false);
        if (!isClickIntent(type) && coolingDown(fingerprint)) return null;
        return inFlight.add(fingerprint) ? new Token(fingerprint, true) : null;
    }

    private static final class Token {
        final String fingerprint;
        final boolean ownsInFlight;

        Token(String fingerprint, boolean ownsInFlight) {
            this.fingerprint = fingerprint;
            this.ownsInFlight = ownsInFlight;
        }
    }

    /**
     * 是否为「用户明确意图的点击类动作」：{@code click} / {@code contextmenu} / {@code dblclick}。
     *
     * <p>这类动作不参与失败冷却压制——冷却是为了抑制「同一输入框被每个按键重试一遍」，
     * 而点击是离散的明确动作，冷却会让用户以为点了没反应。此前只认 {@code click}，
     * 右键在失败后 1.5s 内会被静默吞掉。
     */
    static boolean isClickIntent(String type) {
        return "click".equals(type) || "contextmenu".equals(type) || "dblclick".equals(type);
    }

    /** 兼容旧调用的 finish；无 token 时只能按 fingerprint 释放。 */
    void finish(String fingerprint, boolean succeeded) {
        if (fingerprint == null) return;
        inFlight.remove(fingerprint);
        recordOutcome(fingerprint, succeeded);
    }

    /** 按 token 释放：只有真正占用 inFlight 的拾取才 remove，避免跨动作误释放。 */
    void finishToken(Object token, boolean succeeded) {
        if (!(token instanceof Token)) return;
        Token t = (Token) token;
        if (t.ownsInFlight && t.fingerprint != null) inFlight.remove(t.fingerprint);
        if (t.fingerprint != null && t.ownsInFlight) recordOutcome(t.fingerprint, succeeded);
    }

    private void recordOutcome(String fingerprint, boolean succeeded) {
        if (succeeded) failedAt.remove(fingerprint);
        else failedAt.put(fingerprint, FrameworkClock.currentTimeMillis());
    }

    /** 该元素是否仍在失败冷却期（过期即顺势清理）。 */
    boolean coolingDown(String fingerprint) {
        Long failedAtMs = failedAt.get(fingerprint);
        if (failedAtMs == null) return false;
        if (FrameworkClock.currentTimeMillis() - failedAtMs < failureCooldownMs) return true;
        failedAt.remove(fingerprint);
        return false;
    }

    /**
     * 元素指纹：优先页面侧 {@code cssSelector}，退化到 {@code role|name|tag}。
     *
     * <p>刻意<b>不含坐标</b>——坐标随滚动/重排变化，会把同一元素当成不同元素。
     */
    static String fingerprint(Map<String, Object> info) {
        if (info == null) return null;
        String css = value(info, "cssSelector");
        if (!css.isEmpty()) return css;
        String role = value(info, "role");
        return (role.isEmpty() ? "generic" : role) + "|" + value(info, "name") + "|" + value(info, "tag");
    }

    private static String value(Map<String, Object> info, String key) {
        Object v = info.get(key);
        return v == null ? "" : String.valueOf(v);
    }
}
