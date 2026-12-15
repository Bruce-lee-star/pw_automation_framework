package com.hsbc.cmb.hk.dbb.automation.framework.common.api;

/**
 * Business-owned allowlist for API operations exposed through the MCP bridge.
 *
 * <p>Implementations map operation aliases and non-sensitive references to existing business
 * services. Callers must never provide URLs, HTTP methods, class names, or executable code.
 * Authentication tokens, OTPs, cookies, and other credentials must be consumed internally and
 * represented by {@link ApiOperationResult#sensitiveSuccess()}.</p>
 */
@FunctionalInterface
public interface ApiOperationProvider {

    /**
     * 显式声明已注册、可经 MCP 暴露的业务别名。
     *
     * <p>默认返回空集合：只按正则放行名字是不够的，适配器必须在执行前确认别名确实由业务方注册。
     * provider 不覆盖此方法时，任何 operation 都被拒绝（fail-closed）。</p>
     */
    default java.util.Set<String> allowedOperations() {
        return java.util.Set.of();
    }

    /**
     * Execute one registered operation.
     *
     * @param operation pre-registered business operation alias
     * @param reference opaque, non-sensitive business reference
     * @return operation status and only explicitly reviewed non-sensitive data
     */
    ApiOperationResult execute(String operation, String reference);
}
