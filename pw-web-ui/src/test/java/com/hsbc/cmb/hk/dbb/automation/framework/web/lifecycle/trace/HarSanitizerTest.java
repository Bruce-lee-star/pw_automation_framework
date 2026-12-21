package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** HAR 脱敏：token / cookie / authorization / PAN 不得出现在挂报告产物。 */
public class HarSanitizerTest {

    private static final String RAW = """
            {
              "log": {
                "entries": [
                  {
                    "request": {
                      "url": "https://user:pass@bank.example/api/list?token=RAW_TOKEN_123&page=1",
                      "headers": [
                        {"name": "Authorization", "value": "Bearer RAW_BEARER_TOKEN"},
                        {"name": "Cookie", "value": "SESSION=RAW_COOKIE_VALUE"},
                        {"name": "Content-Type", "value": "application/json"}
                      ],
                      "queryString": [{"name": "token", "value": "RAW_QUERY_TOKEN"}],
                      "cookies": [{"name": "sid", "value": "RAW_COOKIE_SID"}],
                      "postData": {"mimeType": "application/json", "text": "{\\"cardNumber\\":\\"4111111111111111\\",\\"note\\":\\"Authorization: Bearer RAW_BODY_TOKEN\\"}"}
                    },
                    "response": {
                      "content": {"text": "{\\"data\\":{\\"accessToken\\":\\"RAW_RESPONSE_TOKEN\\"}}"}
                    }
                  }
                ]
              }
            }
            """;

    @Test
    public void recursivelyMasksSensitiveFields() throws IOException {
        String sanitized = HarSanitizer.sanitizeJson(RAW);

        for (String secret : new String[]{
                "RAW_TOKEN_123", "RAW_BEARER_TOKEN", "RAW_COOKIE_VALUE", "RAW_QUERY_TOKEN",
                "RAW_COOKIE_SID", "4111111111111111", "RAW_BODY_TOKEN", "RAW_RESPONSE_TOKEN",
                "user:pass"}) {
            assertFalse("敏感值不得出现在脱敏产物: " + secret, sanitized.contains(secret));
        }
        // 非敏感结构仍保留，便于排障
        assertTrue(sanitized.contains("Content-Type"));
        assertTrue(sanitized.contains("application/json"));
        assertTrue(sanitized.contains("bank.example"));
    }

    @Test(expected = IOException.class)
    public void malformedJsonIsRejected() throws IOException {
        HarSanitizer.sanitizeJson("{not-json");
    }
}
