package com.hsbc.cmb.hk.dbb.automation.framework.common.api;

/**
 * Result of an allowlisted business API operation.
 *
 * @param succeeded whether the operation completed successfully
 * @param safeDataJson JSON object containing reviewed, non-sensitive fields
 * @param sensitiveData whether the operation handled sensitive output that must not be returned
 */
public record ApiOperationResult(boolean succeeded, String safeDataJson, boolean sensitiveData) {

    public static ApiOperationResult success(String safeDataJson) {
        return new ApiOperationResult(true, safeDataJson, false);
    }

    public static ApiOperationResult sensitiveSuccess() {
        return new ApiOperationResult(true, null, true);
    }

    public static ApiOperationResult failure() {
        return new ApiOperationResult(false, null, false);
    }
}
