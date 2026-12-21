package com.hsbc.cmb.hk.dbb.automation.framework.common.security;

import org.junit.Test;

import static org.junit.Assert.assertTrue;

/** WebAuthn / 客户端证书相关键必须走框架统一脱敏规则（字段名口径）。 */
public class WebAuthnSensitiveKeysTest {

    @Test
    public void webAuthnAndCertificateSecretsAreRegisteredAsSensitive() {
        for (String key : new String[]{"passphrase", "privateKey", "publicKey", "userHandle"}) {
            assertTrue("body 键必须脱敏: " + key, SensitiveDataSanitizer.isSensitiveBodyKey(key));
        }
    }
}
