package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.ClientCertificateManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.ClientCertificateSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.CustomOptionsManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.SecretValue;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.ClientCertificate;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 客户端证书配置的默认关闭、驱动映射、custom 优先、非法 fail-fast 与 MCP 不继承契约。 */
public class PlaywrightContextManagerClientCertificateTest {

    private static final String ENABLED = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ENABLED.key();
    private static final String ORIGIN = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ORIGIN.key();
    private static final String CERT_PATH = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_CERT_PATH.key();
    private static final String KEY_PATH = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_KEY_PATH.key();
    private static final String PFX_PATH = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PFX_PATH.key();
    private static final String PASSPHRASE = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PASSPHRASE.key();

    private static final String[] ALL_KEYS = {ENABLED, ORIGIN, CERT_PATH, KEY_PATH, PFX_PATH, PASSPHRASE};
    private static final String[] DEFAULTS = {"false", "", "", "", "", ""};

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private String[] originals;

    @Before
    public void resetConfigAndManagers() {
        originals = new String[ALL_KEYS.length];
        for (int i = 0; i < ALL_KEYS.length; i++) {
            originals[i] = System.getProperty(ALL_KEYS[i]);
            System.setProperty(ALL_KEYS[i], DEFAULTS[i]);
        }
        FrameworkConfigManager.clearCache();
        ClientCertificateManager.getInstance().clearAllThreadLocals();
        CustomOptionsManager.removeAllThreadLocals();
    }

    @After
    public void restoreConfigAndManagers() {
        for (int i = 0; i < ALL_KEYS.length; i++) {
            if (originals[i] == null) {
                System.clearProperty(ALL_KEYS[i]);
            } else {
                System.setProperty(ALL_KEYS[i], originals[i]);
            }
        }
        FrameworkConfigManager.clearCache();
        ClientCertificateManager.getInstance().clearAllThreadLocals();
        CustomOptionsManager.removeAllThreadLocals();
    }

    private Path newFile(String name) throws Exception {
        return folder.newFile(name).toPath();
    }

    @Test
    public void disabledByDefaultLeavesClientCertificatesUnset() {
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertNull("默认关闭：不得下发任何客户端证书", options.clientCertificates);
    }

    @Test
    public void configSpecIsMappedToPlaywrightWithoutMixingPathAndBytes() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        System.setProperty(ENABLED, "true");
        System.setProperty(ORIGIN, "https://example.com");
        System.setProperty(CERT_PATH, cert.toString());
        System.setProperty(KEY_PATH, key.toString());
        System.setProperty(PASSPHRASE, "plain-passphrase");
        FrameworkConfigManager.clearCache();

        Browser.NewContextOptions options = new Browser.NewContextOptions();
        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertNotNull(options.clientCertificates);
        assertEquals(1, options.clientCertificates.size());
        ClientCertificate mapped = (ClientCertificate) options.clientCertificates.get(0);
        assertEquals("https://example.com", mapped.origin);
        assertEquals(cert, mapped.certPath);
        assertEquals(key, mapped.keyPath);
        assertNull(mapped.pfxPath);
        assertEquals("plain-passphrase", mapped.passphrase);
        assertNull("路径形态不得同时下发内联字节", mapped.cert);
        assertNull("路径形态不得同时下发内联字节", mapped.key);
        assertNull("路径形态不得同时下发内联字节", mapped.pfx);
    }

    @Test
    public void customSpecOverridesDefaultCertificate() throws Exception {
        Path cert = newFile("cert.pem");
        Path key = newFile("key.pem");
        Path pfx = newFile("identity.pfx");
        System.setProperty(ENABLED, "true");
        System.setProperty(ORIGIN, "https://default.example.com");
        System.setProperty(CERT_PATH, cert.toString());
        System.setProperty(KEY_PATH, key.toString());
        FrameworkConfigManager.clearCache();

        ClientCertificateSpec custom = new ClientCertificateSpec(
                "https://custom.example.com", null, null, pfx, SecretValue.empty());
        ClientCertificateManager.getInstance().set(custom);

        Browser.NewContextOptions options = new Browser.NewContextOptions();
        PlaywrightContextManager.configureDefaultContextOptions(options);
        PlaywrightContextManager.configureCustomContextOptions(options);

        assertEquals(1, options.clientCertificates.size());
        ClientCertificate mapped = (ClientCertificate) options.clientCertificates.get(0);
        assertEquals("custom spec 必须整体覆盖默认证书", "https://custom.example.com", mapped.origin);
        assertEquals(pfx, mapped.pfxPath);
    }

    @Test
    public void missingOriginOrPathsFailFast() throws Exception {
        System.setProperty(ENABLED, "true");
        FrameworkConfigManager.clearCache();
        try {
            PlaywrightContextManager.configureDefaultContextOptions(new Browser.NewContextOptions());
            fail("开启但没有 origin 必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("origin"));
        }

        System.setProperty(ORIGIN, "https://example.com");
        FrameworkConfigManager.clearCache();
        try {
            PlaywrightContextManager.configureDefaultContextOptions(new Browser.NewContextOptions());
            fail("开启但没有证书路径必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("cert+key or pfx"));
        }
    }

    @Test
    public void passphraseIsNeverEchoed() throws Exception {
        Path pfx = newFile("identity.pfx");
        System.setProperty(ENABLED, "true");
        System.setProperty(ORIGIN, "https://example.com");
        System.setProperty(PFX_PATH, pfx.toString());
        System.setProperty(PASSPHRASE, "must-not-appear-in-logs");
        FrameworkConfigManager.clearCache();

        SecretValue passphrase = com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config
                .PlaywrightConfigManager.config().getClientCertificatePassphrase();
        ClientCertificateSpec spec = new ClientCertificateSpec(
                "https://example.com", null, null, pfx, passphrase);

        assertEquals("must-not-appear-in-logs", passphrase.reveal());
        assertFalse(passphrase.toString().contains("must-not-appear-in-logs"));
        assertFalse(spec.toString().contains("must-not-appear-in-logs"));
    }

    @Test
    public void mcpProfilesDoNotInheritSensitiveConfiguration() throws Exception {
        Path pfx = newFile("identity.pfx");
        System.setProperty(ENABLED, "true");
        System.setProperty(ORIGIN, "https://example.com");
        System.setProperty(PFX_PATH, pfx.toString());
        FrameworkConfigManager.clearCache();

        assertNull("MCP 隔离靶场不得继承客户端证书",
                PlaywrightContextSpec.mcpDefault().toOptions().clientCertificates);
        assertNull("MCP 业务对齐 profile 同样不得继承证书/口令",
                PlaywrightContextSpec.mcpBusinessAligned().toOptions().clientCertificates);
    }

    @Test
    public void mappingNeverSetsBothPathAndInlineBytes() {
        ClientCertificateSpec spec = new ClientCertificateSpec(
                "https://example.com", null, null, null,
                new byte[]{1}, new byte[]{2}, null, SecretValue.empty());
        List<ClientCertificate> mapped = PlaywrightContextManager.toPlaywrightClientCertificates(List.of(spec));

        assertEquals(1, mapped.size());
        assertNotNull(mapped.get(0).cert);
        assertNotNull(mapped.get(0).key);
        assertNull(mapped.get(0).certPath);
        assertNull(mapped.get(0).keyPath);
    }
}
