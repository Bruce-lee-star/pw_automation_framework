package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase;

import java.util.List;

/**
 * 一个接口（案例表里的一个 {@code ## METHOD /path} 段）。
 *
 * @param httpMethod  HTTP 方法（GET / POST / …，大写）
 * @param path        接口路径（如 {@code /api/login}）
 * @param fieldNames  请求字段列名（有序；已剔除 status / code 两个断言列）
 * @param rows        案例行（一行一个案例）
 */
public record ApiCaseEndpoint(String httpMethod, String path, List<String> fieldNames, List<ApiCaseRow> rows) {

    public ApiCaseEndpoint {
        fieldNames = fieldNames == null ? List.of() : List.copyOf(fieldNames);
        rows = rows == null ? List.of() : List.copyOf(rows);
    }

    /** 端点标识（{@code POST /api/login}）：用于场景命名、日志与断言消息。 */
    public String endpoint() {
        return httpMethod + " " + path;
    }
}
