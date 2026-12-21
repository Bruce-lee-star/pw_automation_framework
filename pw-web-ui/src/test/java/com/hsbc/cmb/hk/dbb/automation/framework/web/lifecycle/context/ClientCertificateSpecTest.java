package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link ClientCertificateSpec} 的组合校验、路径可读性与口令不回显契约。 */
public class ClientCertificateSpecTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path newFile(String name) throws Exception {
        return folder.newFile(name).toPath();
    }

    @Test
    public void originIsRequired() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        try {
            new ClientCertificateSpec("  ", cert, key, null, SecretValue.of("pw"));
            fail("origin 空白必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("origin"));
        }
    }

    @Test
    public void pemPathPairIsAcceptedAndPassphraseIsMasked() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        SecretValue passphrase = SecretValue.of("super-secret-passphrase");

        ClientCertificateSpec spec = new ClientCertificateSpec(
                "https://example.com", cert, key, null, passphrase);

        assertEquals("https://example.com", spec.origin());
        assertEquals(cert, spec.certPath());
        assertEquals(key, spec.keyPath());
        assertNull(spec.pfxPath());
        assertEquals("super-secret-passphrase", spec.passphrase().reveal());
        assertFalse("toString 不得回显口令", spec.toString().contains("super-secret-passphrase"));
        assertTrue(spec.toString().contains("***"));
        assertFalse("toString 不得回显证书路径", spec.toString().contains("cert.pem"));
    }

    @Test
    public void pfxPathIsAccepted() throws Exception {
        Path pfx = newFile("identity.pfx");
        ClientCertificateSpec spec = new ClientCertificateSpec(
                "https://example.com:8443", null, null, pfx, SecretValue.empty());

        assertEquals(pfx, spec.pfxPath());
        assertNull(spec.certPath());
        assertNull(spec.keyPath());
        assertTrue(spec.toString().contains("PFX_PATH"));
    }

    @Test
    public void pemAndPfxAreMutuallyExclusive() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        Path pfx = newFile("identity.pfx");
        try {
            new ClientCertificateSpec("https://example.com", cert, key, pfx, SecretValue.empty());
            fail("cert+key 与 pfx 不能同时给出");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("either"));
        }
    }

    @Test
    public void neitherPemNorPfxFailsFast() {
        try {
            new ClientCertificateSpec("https://example.com", null, null, null, SecretValue.empty());
            fail("缺少证书必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("requires"));
        }
    }

    @Test
    public void pathAndInlineBytesAreMutuallyExclusive() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        try {
            new ClientCertificateSpec("https://example.com", cert, key, null,
                    new byte[]{1}, null, null, SecretValue.empty());
            fail("路径与内联字节不能同时给出");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("mutually exclusive"));
        }
    }

    @Test
    public void inlineBytesAreDefensivelyCopied() {
        byte[] cert = new byte[]{1, 2, 3};
        byte[] key = new byte[]{4, 5};
        ClientCertificateSpec spec = new ClientCertificateSpec(
                "https://example.com", null, null, null, cert, key, null, SecretValue.empty());
        cert[0] = 99;
        key[0] = 99;

        assertArrayEquals(new byte[]{1, 2, 3}, spec.cert());
        assertArrayEquals(new byte[]{4, 5}, spec.key());
    }

    @Test
    public void missingOrUnreadablePathFailsFast() throws Exception {
        Path missing = folder.getRoot().toPath().resolve("no-such-cert.pem");
        try {
            new ClientCertificateSpec("https://example.com", missing, newFile("key.pem"),
                    null, SecretValue.empty());
            fail("不存在的路径必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("readable"));
        }
    }

    @Test
    public void secretValueMasksItself() {
        String raw = "ENC-masked-check";
        SecretValue value = SecretValue.of(raw);
        assertEquals(raw, value.reveal());
        assertFalse(value.toString().contains(raw));
        assertEquals("SecretValue[***]", value.toString());
    }
}
