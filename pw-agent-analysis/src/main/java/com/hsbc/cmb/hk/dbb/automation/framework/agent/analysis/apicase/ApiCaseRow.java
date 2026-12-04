package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一个接口案例（表格里的一行）。
 *
 * <p><b>字段值</b>是这一行给接口输入的取值（请求体字段），<b>期望</b>是这一行要求的响应结论。
 * 两者分开存：字段值会被合并进需求正文的 UI 步骤（同名输入字段取本行的值），
 * 期望则变成对该次操作触发的后端请求的断言。</p>
 *
 * <p><b>期望 code 的数字/字符串之分是刻意的</b>：响应体的 {@code $.code} 可能是 JSON 数字
 * （{@code 0}），也可能是 JSON 字符串（{@code "0"}）。框架的 JSONPath 比较口径是
 * 「两边都是 Number 才按数值比，否则按 equals」——数字期望配字符串实际（或反过来）必然不等。
 * 因此表格单元格的写法直接决定断言类型：<b>裸数字按 JSON 数字断言，带引号按 JSON 字符串断言</b>。</p>
 *
 * @param fieldValues        请求字段值（有序；列名 → 取值）
 * @param expectedStatus     期望 HTTP 状态码（null = 该表不断言状态码）
 * @param expectedCode       期望业务码原文（null = 该表不断言业务码）
 * @param expectedCodeNumber 期望业务码是否按 JSON 数字比较（true = 数字，false = 字符串）
 */
public record ApiCaseRow(Map<String, String> fieldValues,
                          Integer expectedStatus,
                          String expectedCode,
                          boolean expectedCodeNumber) {

    public ApiCaseRow {
        //  保持表格里的列顺序（Map.copyOf 不保序，场景名会变成字母序，review 时对不上表格）
        fieldValues = fieldValues == null
                ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(fieldValues));
    }

    /** 是否带期望业务码。 */
    public boolean hasExpectedCode() {
        return expectedCode != null;
    }

    /** 是否带期望状态码。 */
    public boolean hasExpectedStatus() {
        return expectedStatus != null;
    }

    /**
     * 字段值（不可变副本）：静态分析要求访问器不得直接返回内部持有的 Map
     * （否则调用方能改到记录内部状态），与 {@code CapturedApiCall} 的同类处理一致。
     */
    @Override
    public Map<String, String> fieldValues() {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(fieldValues));
    }
}
