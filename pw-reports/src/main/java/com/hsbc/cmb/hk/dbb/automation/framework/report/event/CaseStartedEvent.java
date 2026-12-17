package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;

/**
 * 用例开始。
 *
 * <p>新增 {@code kind}/{@code engine} 把范式与引擎拆开；旧调用方仍可用三参构造器，
 * 缺省值为 {@code null}，报告侧按“未知”处理（不臆造 BDD 或 TDD）。</p>
 */
public record CaseStartedEvent(
        String outcomeId,
        String feature,
        String scenario,
        CaseKind kind,
        String engine) implements ReportEvent {

    public CaseStartedEvent(String outcomeId, String feature, String scenario) {
        this(outcomeId, feature, scenario, null, null);
    }

    @Override
    public String type() {
        return "caseStarted";
    }
}
