package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Credentials;
import com.microsoft.playwright.options.VirtualCredential;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link WebAuthnCredentialsManager} 的 spec 校验、一次性 drain / delete 与不回显契约。 */
public class WebAuthnCredentialsManagerTest {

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
    public void generatedSpecOnlyNeedsRpId() {
        WebAuthnCredentialSpec spec = WebAuthnCredentialSpec.generated("example.com");
        assertTrue(spec.isGenerated());
        assertEquals("example.com", spec.rpId());
        assertEquals(0, spec.signCount());
        assertTrue("诊断字符串必须带掩码标记", spec.toString().contains("***"));
    }

    @Test
    public void importedSpecRequiresAllFourFields() {
        try {
            new WebAuthnCredentialSpec("example.com", "id", null,
                    SecretValue.of("private"), "public", 0);
            fail("导入凭据缺 userHandle 必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("together"));
        }
        WebAuthnCredentialSpec full = new WebAuthnCredentialSpec("example.com", "id", "user",
                SecretValue.of("private"), "public", 9);
        assertFalse(full.isGenerated());
        assertEquals(9, full.signCount());
        assertFalse("toString 不得回显私钥", full.toString().contains("private"));
        assertFalse("toString 不得回显 userHandle", full.toString().contains("user"));
    }

    @Test
    public void installGeneratedAndDrainAreOneShot() {
        manager.installGenerated("example.com");
        manager.add(new WebAuthnCredentialSpec("other.com", "id", "user",
                SecretValue.of("private"), "public", 1));
        assertTrue(manager.hasPending());

        List<WebAuthnCredentialSpec> drained = manager.drain();
        assertEquals(2, drained.size());
        assertFalse("drain 后不得残留", manager.hasPending());
        assertTrue(manager.drain().isEmpty());
    }

    @Test
    public void deleteRemovesPendingSpecAndRecordsDriverDeletion() {
        manager.add(new WebAuthnCredentialSpec("example.com", "id-1", "user",
                SecretValue.of("private"), "public", 1));
        manager.delete("id-1");

        assertTrue("待播种 spec 应被移除", manager.get().isEmpty());
        assertTrue("驱动级删除仍待消费", manager.hasPending());
        assertEquals(List.of("id-1"), manager.drainDeletions());
        assertFalse(manager.hasPending());
    }

    @Test
    public void blankRpIdOrIdFailsFast() {
        try {
            manager.installGenerated("  ");
            fail("rpId 空白必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("rpId"));
        }
        try {
            manager.delete(" ");
            fail("credential id 空白必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("id"));
        }
    }

    @Test
    public void captureReadsVirtualCredentialsIntoFrameworkDto() {
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        VirtualCredential nativeCredential = new VirtualCredential();
        nativeCredential.rpId = "example.com";
        nativeCredential.id = "cred-1";
        nativeCredential.userHandle = "user-1";
        nativeCredential.privateKey = "PRIVATE_KEY_VALUE";
        nativeCredential.publicKey = "PUBLIC_KEY_VALUE";
        nativeCredential.signCount = 7;
        when(credentials.get(any(Credentials.GetOptions.class)))
                .thenReturn(List.of(nativeCredential));
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);

        List<WebAuthnCredentialView> views = manager.capture("example.com");

        assertEquals(1, views.size());
        WebAuthnCredentialView view = views.get(0);
        assertEquals("example.com", view.rpId());
        assertEquals("cred-1", view.id());
        assertEquals("PRIVATE_KEY_VALUE", view.privateKey().reveal());
        assertFalse(view.toString().contains("PRIVATE_KEY_VALUE"));
        ArgumentCaptor<Credentials.GetOptions> captor =
                ArgumentCaptor.forClass(Credentials.GetOptions.class);
        verify(credentials).get(captor.capture());
        assertEquals("example.com", captor.getValue().rpId);
    }

    @Test
    public void addCapturedReusesPrivateKeyWithoutEcho() {
        WebAuthnCredentialView view = new WebAuthnCredentialView(
                "example.com", "cred-1", "user-1",
                SecretValue.of("PRIVATE_KEY_VALUE"), "PUBLIC_KEY_VALUE", 9);

        manager.addCaptured(view);

        List<WebAuthnCredentialSpec> specs = manager.get();
        assertEquals(1, specs.size());
        assertEquals("PRIVATE_KEY_VALUE", specs.get(0).privateKey().reveal());
        assertFalse(specs.get(0).toString().contains("PRIVATE_KEY_VALUE"));
    }

    @Test
    public void addingSpecDoesNotCloseActiveContext() {
        BrowserContext context = mock(BrowserContext.class);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);

        manager.installGenerated("example.com");

        assertTrue("spec 应保留到下次建 Context", manager.hasPending());
        verify(context, never()).close();
    }

    @Test
    public void captureDoesNotLazilyCreateContext() {
        TestContextHolder.get().remove(PlaywrightManager.CONTEXT_KEY);

        try {
            manager.capture("example.com");
            fail("无绑定 Context 时不得通过懒初始化启动浏览器");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("No active BrowserContext"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void applyToActiveContextSeedsAndInstallsImmediatelyWithoutQueue() {
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);

        manager.applyToActiveContext(WebAuthnCredentialSpec.generated("example.com"));

        verify(credentials).create("example.com");
        verify(credentials).install();
        assertFalse("即时安装不得进入下次建 Context 队列", manager.hasPending());
    }

    @Test
    public void applyToActiveContextFailsFastWithoutContextOrOnClosedContext() {
        TestContextHolder.get().remove(PlaywrightManager.CONTEXT_KEY);
        try {
            manager.applyToActiveContext(WebAuthnCredentialSpec.generated("example.com"));
            fail("无活跃 Context 时不得静默排入下次建 Context");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("No active BrowserContext"));
        }
        BrowserContext closed = mock(BrowserContext.class);
        when(closed.isClosed()).thenReturn(true);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, closed);
        try {
            manager.applyToActiveContext(WebAuthnCredentialSpec.generated("example.com"));
            fail("已关闭 Context 不得视为活跃");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("No active BrowserContext"));
        }
        assertFalse("失败路径不得残留 pending", manager.hasPending());
    }

    @Test
    public void applyToActiveContextDriverFailureThrowsAndDoesNotQueue() {
        BrowserContext context = mock(BrowserContext.class);
        Credentials credentials = mock(Credentials.class);
        when(context.credentials()).thenReturn(credentials);
        org.mockito.Mockito.doThrow(new IllegalStateException("driver boom"))
                .when(credentials).install();
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);

        try {
            manager.applyToActiveContext(WebAuthnCredentialSpec.generated("example.com"));
            fail("显式即时安装失败必须 fail-fast");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Failed to install WebAuthn credential"));
        }
        verify(credentials).create("example.com");
        assertFalse("驱动失败不得回落为待播种 spec", manager.hasPending());
    }

    @Test
    public void exportStorageStateIncludesCredentials() throws Exception {
        BrowserContext context = mock(BrowserContext.class);
        TestContextHolder.get().set(PlaywrightManager.CONTEXT_KEY, context);
        Path target = Files.createTempDirectory("pw-webauthn-state").resolve("nested").resolve("state.json");

        manager.exportStorageState(target);

        ArgumentCaptor<BrowserContext.StorageStateOptions> captor =
                ArgumentCaptor.forClass(BrowserContext.StorageStateOptions.class);
        verify(context).storageState(captor.capture());
        assertEquals(Boolean.TRUE, captor.getValue().credentials);
        assertEquals(target, captor.getValue().path);
    }
}
