package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * {@link ConfigReader#getProperty} 宽松读取契约（Serenity 风格业务入口，2026-10-31）。
 *
 * <p>语义对齐 {@link ConfigReader#resolve(String, String)}：空白值算命中、null 才算未命中；
 * 未登记键走 {@link ConfigReader#DEFAULT_PRECEDENCE}，已登记键自动用注册表声明层序；
 * 环境变量层不可在单测中注入（{@code System.getenv} 只读），以 {@link ConfigReader#toEnvKey}
 * 键名归一映射 + 系统属性层命中为代表验证。
 */
public class ConfigReaderTest {

    private static final String UNREGISTERED_KEY = "config.reader.test.no.such.key";

    private final List<String> dirtyProps = new ArrayList<>();

    @After
    public void cleanup() {
        for (String k : dirtyProps) {
            System.clearProperty(k);
        }
        dirtyProps.clear();
    }

    private void setProp(String key, String value) {
        System.setProperty(key, value);
        dirtyProps.add(key);
    }

    @Test
    public void getPropertyReturnsNullWhenAllLayersMiss() {
        assertNull(ConfigReader.getProperty(UNREGISTERED_KEY));
    }

    @Test
    public void getPropertyFallsBackToDefaultValue() {
        assertEquals("fallback",
                ConfigReader.getProperty(UNREGISTERED_KEY, "fallback"));
    }

    @Test
    public void getPropertyWithExplicitNullDefaultReturnsNull() {
        assertNull(ConfigReader.getProperty(UNREGISTERED_KEY, null));
    }

    @Test
    public void getPropertyReadsSystemPropertyLayer() {
        setProp(UNREGISTERED_KEY, "sysprop-value");
        assertEquals("sysprop-value", ConfigReader.getProperty(UNREGISTERED_KEY));
        assertEquals("sysprop-value", ConfigReader.getProperty(UNREGISTERED_KEY, "fallback"));
    }

    @Test
    public void getPropertyBlankValueCountsAsHit() {
        setProp(UNREGISTERED_KEY, "");
        assertEquals("", ConfigReader.getProperty(UNREGISTERED_KEY));
        // 空白命中 ⇒ 默认值不生效（与 resolve 语义一致）
        assertEquals("", ConfigReader.getProperty(UNREGISTERED_KEY, "fallback"));
    }

    @Test
    public void getPropertyRespectsRegisteredKeyPrecedence() {
        String registeredKey = ConfigRegistry.FRAMEWORK_RECORDING_ENABLED.key();
        setProp(registeredKey, "false");
        assertEquals("false", ConfigReader.getProperty(registeredKey));
        assertEquals("false", ConfigReader.getProperty(registeredKey, "true"));
    }

    @Test
    public void contextMediaKeysAreRegisteredWithEmptyDefaults() {
        ConfigRegistry forcedColors = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_FORCED_COLORS;
        ConfigRegistry contrast = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CONTRAST;

        assertEquals("playwright.context.forcedColors", forcedColors.key());
        assertEquals("playwright.context.contrast", contrast.key());
        assertEquals("默认留空 = 不覆盖 Playwright 默认值", "", forcedColors.defaultValue());
        assertEquals("默认留空 = 不覆盖 Playwright 默认值", "", contrast.defaultValue());
        assertEquals(forcedColors, ConfigRegistry.of(forcedColors.key()));
        assertEquals(contrast, ConfigRegistry.of(contrast.key()));
        assertEquals("注册表键必须唯一（防 golden 基线漂移）",
                ConfigRegistry.all().size(),
                ConfigRegistry.all().stream().map(ConfigRegistry::key).distinct().count());
    }

    /** WebAuthn / 客户端证书配置键的 golden 基线：键唯一、默认空/false、描述中文且不回显秘密。 */
    @Test
    public void webAuthnAndClientCertificateKeysAreRegisteredWithSafeDefaults() {
        String[][] expected = {
                {"playwright.context.webAuthn.enabled", "false"},
                {"playwright.context.webAuthn.rpId", ""},
                {"playwright.context.clientCertificate.enabled", "false"},
                {"playwright.context.clientCertificate.origin", ""},
                {"playwright.context.clientCertificate.certPath", ""},
                {"playwright.context.clientCertificate.keyPath", ""},
                {"playwright.context.clientCertificate.pfxPath", ""},
                {"playwright.context.clientCertificate.passphrase", ""},
        };
        for (String[] pair : expected) {
            ConfigRegistry entry = ConfigRegistry.of(pair[0]);
            org.junit.Assert.assertNotNull("新增键必须登记在 ConfigRegistry（SSoT）: " + pair[0], entry);
            assertEquals("默认空/false，禁止预置秘密: " + pair[0], pair[1], entry.defaultValue());
            assertEquals("键必须可从注册表反查: " + pair[0], entry, ConfigRegistry.of(pair[0]));
            org.junit.Assert.assertTrue("描述必须为中文: " + pair[0],
                    entry.description().chars().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF));
            org.junit.Assert.assertFalse("描述不得回显口令值: " + pair[0],
                    entry.description().contains("passphrase="));
        }
        assertEquals("注册表键必须唯一（防 golden 基线漂移）",
                ConfigRegistry.all().size(),
                ConfigRegistry.all().stream().map(ConfigRegistry::key).distinct().count());
    }

    /** HAR 录制配置 golden：键唯一、默认安全（关闭 + OMIT + MINIMAL）、中文描述。 */
    @Test
    public void recordHarKeysAreRegisteredWithSafeDefaults() {
        String[][] expected = {
                {"playwright.context.recordHar.enabled", "false"},
                {"playwright.context.recordHar.dir", "target/reports/hars"},
                {"playwright.context.recordHar.content", "OMIT"},
                {"playwright.context.recordHar.mode", "MINIMAL"},
                {"playwright.context.recordHar.urlFilter", ""},
                {"playwright.context.recordHar.retention.days", "7"},
                {"playwright.context.recordHar.retention.maxFiles", "200"},
                {"playwright.context.recordHar.closeWaitTimeoutSeconds", "10"},
                {"playwright.codegen.cdp.enable.timeout.ms", "5000"},
                {"playwright.codegen.cdp.send.timeout.ms", "15000"},
        };
        for (String[] pair : expected) {
            ConfigRegistry entry = ConfigRegistry.of(pair[0]);
            org.junit.Assert.assertNotNull("新增键必须登记在 ConfigRegistry（SSoT）: " + pair[0], entry);
            assertEquals("默认必须安全: " + pair[0], pair[1], entry.defaultValue());
            assertEquals("键必须可从注册表反查: " + pair[0], entry, ConfigRegistry.of(pair[0]));
            org.junit.Assert.assertTrue("描述必须为中文: " + pair[0],
                    entry.description().chars().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF));
        }
        assertEquals("注册表键必须唯一（防 golden 基线漂移）",
                ConfigRegistry.all().size(),
                ConfigRegistry.all().stream().map(ConfigRegistry::key).distinct().count());
    }

    @Test
    public void envKeyNormalizationMapsDotsAndDashes() {
        assertEquals("API_BASE_URI", ConfigReader.toEnvKey("api.base.uri"));
        assertEquals("FRAMEWORK_PLAYWRIGHT_HEADLESS",
                ConfigReader.toEnvKey("framework.playwright.headless"));
        assertEquals("ROUTE_CAPTURE_ALL_TYPE", ConfigReader.toEnvKey("route-capture-all-type"));
    }
}
