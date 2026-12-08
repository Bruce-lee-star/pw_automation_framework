package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;

import java.util.Objects;

/**
 * 通道逐动作超时的显式配置面。
 *
 * <p>MCP 浏览器工具与 StepPlan 共用 {@link PlaywrightChannel}，但两者的超时来源不同：
 * MCP 应跟业务 web 配置（导航/元素），{@code run_plan} 必须保留 {@link ActionTypePolicy}
 * 的策略默认。因此不能全局替换 {@code timeoutFor}，只在构造通道时注入本 profile。</p>
 */
public final class TimeoutProfile {

    private final boolean policyDefaults;
    private final long navigationTimeoutMs;
    private final long elementTimeoutMs;

    private TimeoutProfile(boolean policyDefaults, long navigationTimeoutMs, long elementTimeoutMs) {
        if (!policyDefaults) {
            if (navigationTimeoutMs <= 0 || elementTimeoutMs <= 0) {
                throw new IllegalArgumentException("timeouts must be positive");
            }
        }
        this.policyDefaults = policyDefaults;
        this.navigationTimeoutMs = navigationTimeoutMs;
        this.elementTimeoutMs = elementTimeoutMs;
    }

    /** StepPlan / legacy 路径：完全沿用 {@link ActionTypePolicy} 的逐动作默认。 */
    public static TimeoutProfile policyDefaults() {
        return new TimeoutProfile(true, 0, 0);
    }

    /** MCP 浏览器工具：导航走 web 导航超时，其余元素动作走 web 元素超时。 */
    public static TimeoutProfile webConfig() {
        PlaywrightConfigManager config = PlaywrightConfigManager.config();
        long navigation = config == null ? 0 : config.getNavigationTimeout();
        long element = config == null ? 0 : config.getElementCheckTimeout();
        return new TimeoutProfile(false,
                positiveOrDefault(navigation, ActionTypePolicy.of(Command.ActionType.NAVIGATE)
                        .defaultTimeout().toMillis()),
                positiveOrDefault(element, ActionTypePolicy.of(Command.ActionType.WAIT)
                        .defaultTimeout().toMillis()));
    }

    /** 测试缝合点：显式给定导航/元素超时。 */
    static TimeoutProfile of(long navigationTimeoutMs, long elementTimeoutMs) {
        return new TimeoutProfile(false, navigationTimeoutMs, elementTimeoutMs);
    }

    public long timeoutMillis(Command.ActionType action) {
        Objects.requireNonNull(action, "action");
        if (policyDefaults) {
            return ActionTypePolicy.of(action).defaultTimeout().toMillis();
        }
        return switch (action) {
            case NAVIGATE -> navigationTimeoutMs;
            case SWITCH_TO_POPUP -> ActionTypePolicy.of(action).defaultTimeout().toMillis();
            default -> elementTimeoutMs;
        };
    }

    private static long positiveOrDefault(long value, long fallback) {
        return value > 0 ? value : fallback;
    }
}
