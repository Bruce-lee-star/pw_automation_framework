package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Public API compare configuration contract: only {@code api.compare.target.base-uri}
 * is needed. Capture activation is derived from compare intent or the orchestrator phase.
 */
public class MigrationKeysTest {

    @After
    public void clearProperties() {
        System.clearProperty("api.compare.target.base-uri");
    }

    @Test
    public void captureIsOffByDefaultAndDrivenByCompareIntent() {
        assertFalse("no compare intent keeps capture off", ApiCompareConfig.captureActive());
        System.setProperty("api.compare.target.base-uri", "https://target.example");
        assertTrue("configured compare target activates capture", ApiCompareConfig.captureActive());
    }

    @Test
    public void migrationInternalsAreNotPublicConfigKeys() {
        for (ConfigRegistry key : ConfigRegistry.all()) {
            assertFalse("internal migration key must not be registered: " + key.key(),
                    key.key().startsWith("api.migration."));
        }
    }
}
