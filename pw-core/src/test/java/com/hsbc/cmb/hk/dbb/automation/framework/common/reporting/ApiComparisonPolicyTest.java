package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 代码内 per-API 比对策略的契约：不可变、归一化、值形态识别，以及证据链的传播。
 *
 * <p>策略只承载“特定 API / 特定调用”的动态规则；跨 API 的通用噪音仍由配置文件负责。</p>
 */
public class ApiComparisonPolicyTest {

    @Test
    public void factoriesAreImmutableAndNormalized() {
        ApiComparisonPolicy base = ApiComparisonPolicy.empty();
        ApiComparisonPolicy next = base.ignoreFields(" OrderNumber ", "ORDERNUMBER")
                .ignorePaths(" Response.Body.Items[*].Amount ")
                .volatileFields(" X-Trace-Id ")
                .ignoreRequestHeaders(" X-Correlation-Uuid ");

        assertTrue(base.isEmpty());
        assertFalse(next.isEmpty());
        assertEquals(Set.of("ordernumber"), next.ignoreFields());
        assertEquals(Set.of("response.body.items[*].amount"), next.ignorePaths());
        assertEquals(Set.of("x-trace-id"), next.volatileFields());
        assertEquals(Set.of("x-correlation-uuid"), next.ignoredHeaders());

        assertTrue(next.ignoresField("response.body.items[0].orderNumber"));
        assertTrue(next.ignoresHeader("X-CORRELATION-UUID"));
        assertTrue(next.isVolatileField("response.headers.x-trace-id"));
        assertFalse(next.ignoresField("response.body.items[0].amount"));
        assertFalse(next.ignoresField("response.body.order_number"));

        assertThrows(UnsupportedOperationException.class, () -> next.ignoreFields().add("other"));
        assertThrows(UnsupportedOperationException.class,
                () -> next.headerValuePatterns().put(ValuePattern.NUMERIC, Set.of("other")));
    }

    @Test
    public void uuidPatternMatchesBothCanonicalAndCompactForms() {
        assertTrue(ValuePattern.UUID.matches("123e4567-e89b-12d3-a456-426614174000"));
        assertTrue(ValuePattern.UUID.matches("123e4567e89b12d3a456426614174000"));
        assertTrue(ValuePattern.UUID.matches("123E4567-E89B-12D3-A456-426614174000"));
        assertFalse(ValuePattern.UUID.matches("not-a-uuid"));
        assertEquals("UUID", ValuePattern.UUID.token());
        assertSame(ValuePattern.UUID, ValuePattern.fromToken("UUID"));

        ValuePattern custom = ValuePattern.custom("^CUST-[0-9]+$");
        assertTrue(custom.matches("CUST-42"));
        assertFalse(ValuePattern.UUID.matches("CUST-42"));
        assertThrows(IllegalArgumentException.class, () -> ValuePattern.custom("  "));
    }

    @Test
    public void headerValuesAreNormalizedOnlyForMatchingNameAndPattern() {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Correlation-Uuid");

        assertEquals("<uuid>", policy.normalizeHeaderValue(
                "x-correlation-uuid", "123e4567-e89b-12d3-a456-426614174000"));
        assertEquals("<uuid>", policy.normalizeHeaderValue(
                "X-Correlation-Uuid", "123e4567e89b12d3a456426614174000"));
        assertEquals("plain", policy.normalizeHeaderValue("X-Correlation-Uuid", "plain"));
        assertEquals("123e4567-e89b-12d3-a456-426614174000",
                policy.normalizeHeaderValue("X-Other", "123e4567-e89b-12d3-a456-426614174000"));
        assertEquals("value", policy.normalizeHeaderValue(null, "value"));
        assertNull(policy.normalizeHeaderValue("X-Correlation-Uuid", null));
    }

    @Test
    public void fromPartsReturnsNormalizedImmutablePolicy() {
        ApiComparisonPolicy policy = ApiComparisonPolicy.fromParts(
                Arrays.asList(" Amount ", null), List.of(), null, List.of(" X-Id "),
                Map.of(ValuePattern.NUMERIC, List.of(" X-Count ")));

        assertEquals(Set.of("amount"), policy.ignoreFields());
        assertTrue(policy.ignorePaths().isEmpty());
        assertTrue(policy.volatileFields().isEmpty());
        assertEquals(Set.of("x-id"), policy.ignoredHeaders());
        assertEquals(Set.of("x-count"), policy.headerValuePatterns().get(ValuePattern.NUMERIC));
        assertEquals("<numeric>", policy.normalizeHeaderValue("X-Count", "42"));
        assertEquals("ABC", policy.normalizeHeaderValue("X-Count", "ABC"));
        assertThrows(UnsupportedOperationException.class, () -> policy.ignoreFields().add("other"));
    }

    @Test
    public void evidenceCarriesPolicyThroughToBuilder() {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("orderNumber");
        ApiCallEvidence evidence = ApiCallEvidence.builder()
                .method("POST")
                .comparisonPolicy(policy)
                .build();

        assertSame(policy, evidence.getComparisonPolicy());
        assertSame(policy, evidence.toBuilder().build().getComparisonPolicy());

        assertTrue(ApiCallEvidence.builder().method("POST").build().getComparisonPolicy().isEmpty());
        assertTrue(ApiCallEvidence.builder().method("POST").comparisonPolicy(null)
                .build().getComparisonPolicy().isEmpty());
    }
}
