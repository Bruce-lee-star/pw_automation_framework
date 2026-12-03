package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * 会话级治理预算：调用次数、输入字符数与单次执行时长。
 */
public record GovernanceBudget(int maxCallsPerSession, int maxInputChars, long maxExecutionMillis) {

    public GovernanceBudget {
        if (maxCallsPerSession <= 0 || maxInputChars <= 0 || maxExecutionMillis <= 0L) {
            throw new IllegalArgumentException("governance budget values must be positive");
        }
    }

    /** 不限额仅用于测试；生产装配必须显式配置。 */
    public static GovernanceBudget unlimited() {
        return new GovernanceBudget(Integer.MAX_VALUE, Integer.MAX_VALUE, Long.MAX_VALUE);
    }
}
