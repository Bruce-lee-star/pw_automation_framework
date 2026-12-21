package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link WebAuthnCredentialsManager} 的 spec 校验、一次性 drain / delete 与不回显契约。 */
public class WebAuthnCredentialsManagerTest {

    private final WebAuthnCredentialsManager manager = WebAuthnCredentialsManager.getInstance();

    @Before
    public void cleanBefore() {
        manager.clearAllThreadLocals();
    }

    @After
    public void cleanAfter() {
        manager.clearAllThreadLocals();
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
}
