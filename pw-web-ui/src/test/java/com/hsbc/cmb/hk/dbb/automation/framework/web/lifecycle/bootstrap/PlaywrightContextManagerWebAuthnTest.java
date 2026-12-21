package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.SecretValue;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.WebAuthnCredentialSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.WebAuthnCredentialsManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Credentials;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** WebAuthn 播种/安装接线：默认关闭、配置生成、导入映射、fail-fast 与驱动 fail-open。 */
public class PlaywrightContextManagerWebAuthnTest {

    private static final String ENABLED = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_WEBAUTHN_ENABLED.key();
    private static final String RP_ID = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_WEBAUTHN_RP_ID.key();

    private String originalEnabled;
    private String originalRpId;

    @Before
    public void resetConfigAndManager() {
        originalEnabled = System.getProperty(ENABLED);
        originalRpId = System.getProperty(RP_ID);
        System.setProperty(ENABLED, "false");
        System.setProperty(RP_ID, "");
        FrameworkConfigManager.clearCache();
        WebAuthnCredentialsManager.getInstance().clearAllThreadLocals();
    }

    @After
    public void restoreConfigAndManager() {
        if (originalEnabled == null) {
            System.clearProperty(ENABLED);
        } else {
            System.setProperty(ENABLED, originalEnabled);
        }
        if (originalRpId == null) {
            System.clearProperty(RP_ID);
        } else {
            System.setProperty(RP_ID, originalRpId);
        }
        FrameworkConfigManager.clearCache();
        WebAuthnCredentialsManager.getInstance().clearAllThreadLocals();
    }

    @Test
    public void disabledByDefaultDoesNotTouchCredentials() {
        BrowserContext context = mock(BrowserContext.class);

        PlaywrightContextManager.enableWebAuthn(context);

        verify(context, never()).credentials();
    }

    @Test
    public void generatedSpecIsCreatedAndInstalled() {
        WebAuthnCredentialsManager.getInstance().installGenerated("example.com");
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);

        PlaywrightContextManager.enableWebAuthn(context);

        verify(credentials).create("example.com");
        verify(credentials).install();
    }

    @Test
    public void importedSpecMapsAllFieldsAndInstalls() {
        WebAuthnCredentialsManager.getInstance().add(new WebAuthnCredentialSpec(
                "example.com", "cred-id", "user-handle", SecretValue.of("private-key"), "public-key", 7));
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);

        PlaywrightContextManager.enableWebAuthn(context);

        ArgumentCaptor<Credentials.CreateOptions> captor =
                ArgumentCaptor.forClass(Credentials.CreateOptions.class);
        verify(credentials).create(eq("example.com"), captor.capture());
        Credentials.CreateOptions options = captor.getValue();
        assertEquals("cred-id", options.id);
        assertEquals("user-handle", options.userHandle);
        assertEquals("private-key", options.privateKey);
        assertEquals("public-key", options.publicKey);
        assertEquals(Integer.valueOf(7), options.signCount);
        verify(credentials).install();
    }

    @Test
    public void configRpIdSeedsOneGeneratedCredential() {
        System.setProperty(ENABLED, "true");
        System.setProperty(RP_ID, "example.com");
        FrameworkConfigManager.clearCache();
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);

        PlaywrightContextManager.enableWebAuthn(context);

        verify(credentials).create("example.com");
        verify(credentials).install();
    }

    @Test
    public void enabledWithoutRpIdAndSpecFailsFast() {
        System.setProperty(ENABLED, "true");
        FrameworkConfigManager.clearCache();
        BrowserContext context = mock(BrowserContext.class);

        try {
            PlaywrightContextManager.enableWebAuthn(context);
            fail("enabled=true 但 rpId/spec 皆空必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertEquals(true, expected.getMessage().contains("rpId"));
        }
        verify(context, never()).credentials();
    }

    @Test
    public void driverFailureIsFailOpen() {
        WebAuthnCredentialsManager.getInstance().installGenerated("example.com");
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        when(credentials.create("example.com")).thenThrow(new IllegalStateException("driver gone"));

        PlaywrightContextManager.enableWebAuthn(context);

        verify(credentials, never()).install();
    }

    @Test
    public void driverFailureRetainsSpecsForRetry() {
        WebAuthnCredentialsManager.getInstance().installGenerated("example.com");
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        when(credentials.create("example.com")).thenThrow(new IllegalStateException("driver gone"));

        PlaywrightContextManager.enableWebAuthn(context);

        assertTrue("驱动失败后 spec 必须保留供重试",
                WebAuthnCredentialsManager.getInstance().hasPending());
        assertEquals(1, WebAuthnCredentialsManager.getInstance().get().size());
        verify(credentials, never()).install();
    }

    @Test
    public void pendingDeleteIsAppliedWithoutInstallingAuthenticator() {
        WebAuthnCredentialsManager.getInstance().delete("cred-to-delete");
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);

        PlaywrightContextManager.enableWebAuthn(context);

        verify(credentials).delete("cred-to-delete");
        verify(credentials, never()).install();
        assertFalse("删除 id 已被一次性消费",
                WebAuthnCredentialsManager.getInstance().hasPending());
    }
}
