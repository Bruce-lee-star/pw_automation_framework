package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ApiCompareConfigTest {

    @Test
    public void normalizesSchemeHostDefaultPortAndTrailingSlash() {
        assertEquals("http://example.com/Api",
                ApiCompareConfig.normalizeBaseUri("HTTP://Example.COM:80/Api/"));
        assertEquals("https://example.com",
                ApiCompareConfig.normalizeBaseUri("https://EXAMPLE.com:443/"));
        assertEquals("https://example.com:8443/api",
                ApiCompareConfig.normalizeBaseUri("https://example.com:8443/api/"));
    }

    @Test
    public void sameBaseUriKeepsPathCaseSensitive() {
        assertTrue(ApiCompareConfig.sameBaseUri("http://EXAMPLE.com:80/Api/", "http://example.com/Api"));
        assertTrue(ApiCompareConfig.sameBaseUri("https://example.com:443", "https://EXAMPLE.COM/"));
        assertFalse(ApiCompareConfig.sameBaseUri("http://example.com/Api", "http://example.com/api"));
        assertFalse(ApiCompareConfig.sameBaseUri("http://example.com:8080/api", "http://example.com/api"));
    }

    @Test
    public void ignorePathsReadsInternalMigrationCsvConfig() {
        String key = ApiCompareConfig.MIGRATION_IGNORE_PATHS_KEY;
        String previous = System.getProperty(key);
        try {
            System.clearProperty(key);
            assertTrue(ApiCompareConfig.ignorePaths().isEmpty());
            System.setProperty(key, "date , response.headers.x-request-id,");
            assertEquals(List.of("date", "response.headers.x-request-id"),
                    ApiCompareConfig.ignorePaths());
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    public void rejectsInvalidBaseUris() {
        assertThrows(IllegalArgumentException.class,
                () -> ApiCompareConfig.normalizeBaseUri("ftp://example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ApiCompareConfig.normalizeBaseUri("http://example.com/api?x=1"));
        assertThrows(IllegalArgumentException.class,
                () -> ApiCompareConfig.normalizeBaseUri("http://user:pass@example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ApiCompareConfig.normalizeBaseUri("http:///api"));
    }
}