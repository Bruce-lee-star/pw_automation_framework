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
     * Execute one registered operation.
     *
     * @param operation pre-registered business operation alias
     * @param reference opaque, non-sensitive business reference
     * @return operation status and only explicitly reviewed non-sensitive data
     */
    ApiOperationResult execute(String operation, String reference);
}
