package com.hsbc.cmb.hk.dbb.automation.framework.common.security;

/**
 * Business-owned provider for runtime secrets used by controlled browser actions.
 *
 * <p>Implementations resolve an opaque, non-secret reference using the business repository's
 * configuration and decryption facilities. Returned characters are cleared by the caller after use.
 * Implementations must not log the reference together with resolved values, or expose values in errors.</p>
 */
@FunctionalInterface
public interface SecretProvider {

    /**
     * Resolve a non-secret business reference to a secret value.
     *
     * @param reference non-secret alias understood by the business repository
     * @return secret characters; ownership transfers to the caller
     */
    char[] resolve(String reference);
}
