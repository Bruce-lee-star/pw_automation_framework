package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 规范化：排序后比较，同内容不同顺序必须判等（不变量 I5 / 目标 G4）。 */
class CanonicalizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("JSON Object 递归按键排序：书写顺序不同也判等")
    void objectKeysAreSortedRecursively() throws Exception {
        Canonicalizer canonicalizer = new Canonicalizer(true, List.of());
        var left = MAPPER.readTree("{\"b\":1,\"a\":{\"y\":2,\"x\":3}}");
        var right = MAPPER.readTree("{\"a\":{\"x\":3,\"y\":2},\"b\":1}");
        assertThat(canonicalizer.canonicalize(left)).isEqualTo(canonicalizer.canonicalize(right));
    }

    @Test
    @DisplayName("数值：1 与 1.0 等价；100 与 1e2 等价")
    void numbersUseStrippedBigDecimal() throws Exception {
        Canonicalizer canonicalizer = new Canonicalizer(true, List.of());
        assertThat(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":1}")))
                .isEqualTo(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":1.0}")));
        assertThat(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":100}")))
                .isEqualTo(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":1e2}")));
    }

    @Test
    @DisplayName("数组：默认保序（顺序不同即不同）；关闭保序后按多重集判等")
    void arrayOrderCanBeIgnored() throws Exception {
        var a = MAPPER.readTree("{\"items\":[1,2,3]}");
        var b = MAPPER.readTree("{\"items\":[3,1,2]}");
        assertThat(new Canonicalizer(true, List.of()).canonicalize(a))
                .isNotEqualTo(new Canonicalizer(true, List.of()).canonicalize(b));
        assertThat(new Canonicalizer(false, List.of()).canonicalize(a))
                .isEqualTo(new Canonicalizer(false, List.of()).canonicalize(b));
    }

    @Test
    @DisplayName("字符串去首尾空白、内部空白保留")
    void textIsStripped() throws Exception {
        Canonicalizer canonicalizer = new Canonicalizer(true, List.of());
        assertThat(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":\"  x y  \"}")))
                .isEqualTo(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":\"x y\"}")));
        assertThat(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":\"x y\"}")))
                .isNotEqualTo(canonicalizer.canonicalize(MAPPER.readTree("{\"a\":\"xy\"}")));
    }

    @Test
    @DisplayName("JSON Object 字段统一小写并递归排序：大小写差异不再产生假差异")
    void objectKeysAreLowercasedAndSorted() throws Exception {
        Canonicalizer canonicalizer = new Canonicalizer(true, List.of());
        var upper = MAPPER.readTree("{\"Zeta\":1,\"ALPHA\":2,\"nested\":{\"UserID\":3,\"Name\":\"Bob\"}}");
        var lower = MAPPER.readTree("{\"zeta\":1,\"alpha\":2,\"nested\":{\"userid\":3,\"name\":\"Bob\"}}");
        var canonical = canonicalizer.canonicalize(upper);
        assertThat(canonical).isEqualTo(canonicalizer.canonicalize(lower));
        assertThat(canonical.fieldNames()).toIterable().containsExactly("alpha", "nested", "zeta");
        assertThat(canonical.path("nested").fieldNames()).toIterable()
                .containsExactly("name", "userid");
    }

    @Test
    @DisplayName("Map 排序：键统一小写后升序、值保留大小写")
    void mapsAreSorted() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("Zeta", "Value-Z");
        source.put("ALPHA", "Value-A");
        Map<String, String> sorted = Canonicalizer.canonicalMap(source);
        assertThat(sorted.keySet()).containsExactly("alpha", "zeta");
        assertThat(sorted.get("alpha")).isEqualTo("Value-A");
        assertThat(sorted.get("zeta")).isEqualTo("Value-Z");
    }

    @Test
    @DisplayName("文本规范化：去 BOM、CRLF 归一、去首尾空白")
    void textNormalization() {
        assertThat(Canonicalizer.canonicalText("\uFEFFa\r\nb\r\n  "))
                .isEqualTo("a\nb");
    }

    @Test
    @DisplayName("易变 path 命中：$..timestamp / $..traceId 及其数组下标形态")
    void volatilePathMatching() {
        Canonicalizer canonicalizer = new Canonicalizer(true, List.of("$..timestamp", "$..traceId"));
        assertThat(canonicalizer.isVolatilePath("response.body.timestamp")).isTrue();
        assertThat(canonicalizer.isVolatilePath("response.body.items[0].traceId")).isTrue();
        assertThat(canonicalizer.isVolatilePath("response.body.items[0].amount")).isFalse();
    }
}