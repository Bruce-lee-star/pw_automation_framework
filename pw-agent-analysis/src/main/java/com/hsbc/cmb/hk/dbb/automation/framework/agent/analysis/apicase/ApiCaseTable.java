package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase;

import java.util.List;

/**
 * 一份接口案例表（一个 md 文件；文件里可以有多段 {@code ## METHOD /path}，即多个接口）。
 *
 * @param sourceName 来源文件名（用于报错定位）
 * @param endpoints  案例表里的接口（有序）
 */
public record ApiCaseTable(String sourceName, List<ApiCaseEndpoint> endpoints) {

    public ApiCaseTable {
        endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
    }

    /** 案例总数（每个接口的行数之和）。 */
    public int caseCount() {
        return endpoints.stream().mapToInt(e -> e.rows().size()).sum();
    }
}
