package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Credentials;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link WebAuthn} 场景级门面的即时安装与显式预播种行为。 */
public class WebAuthnFacadeTest {

    private final WebAuthnCredentialsManager manager = WebAuthnCredentialsManager.getInstance();

    @Before
    public void cleanBefore() {
        manager.clearAllThreadLocals();
        TestContextHolder.get().remove(PlaywrightManager.CONTEXT_KEY);
    }

    @After
    public void cleanAfter() {
        manager.clearAllThreadLocals();
        TestContextHolder.get().remove(PlaywrightManager.CONTEXT_KEY);
    }

    @Test
    public void useAppliesPasskeyToActiveContextImmediately() {
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);

        WebAuthn.passkey("example.com").use();

        verify(credentials).create("example.com");
        verify(credentials).install();
        assertFalse("use() 只作用于当前场景，不留下跨场景队列", manager.hasPending());
    }

    @Test
    public void useDelegatesImportedSpec() {
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);
        WebAuthnCredentialSpec spec = new WebAuthnCredentialSpec("example.com", "id-1", "user-1",
                SecretValue.of("private-key"), "public-key", 3);

        WebAuthn.Scenario scenario = WebAuthn.credential(spec);
        assertEquals(spec, scenario.spec());
        scenario.use();

        verify(credentials).create(
                org.mockito.ArgumentMatchers.eq("example.com"),
                org.mockito.ArgumentMatchers.any(Credentials.CreateOptions.class));
        verify(credentials).install();
        assertFalse(manager.hasPending());
    }

    @Test
    public void useFailsFastWhenNoActiveContext() {
        try {
            WebAuthn.passkey("example.com").use();
            fail("use() 不得隐式排入下一场景");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("No active BrowserContext"));
        }
        assertFalse(manager.hasPending());
    }

    @Test
    public void useInNextContextKeepsExplicitDeferredSemantics() {
        WebAuthn.passkey("example.com").useInNextContext();

        assertTrue(manager.hasPending());
        assertEquals(1, manager.get().size());
    }
}