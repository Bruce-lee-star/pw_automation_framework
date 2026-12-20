package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdGenerator;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;

/**
 * 用例开始。
 *
 * <p>{@code kind}/{@code engine} 把范式与引擎拆开；{@code canonicalCaseId} 是 L2 生成的
 * 执行 ID（证据侧 caseId），{@code outcomeId} 是报告产物唯一键（同名冲突时带 -2/-3 后缀）。
 * 两者分开后，证据再也不会因为产物后缀而丢掉 feature/scenario/status。{@code logicalCaseKey}
 * 是跨轮稳定的用例键，无 API 证据的 case 也要靠它与证据侧 case 同口径配对。</p>
 *
 * <p>旧调用方仍可用三参 / 五参 / 六参构造器；缺省 canonical 等于 outcomeId，
 * 缺省逻辑键按范式 + feature + scenario 派生。</p>
 */
public record CaseStartedEvent(
        String outcomeId,
        String feature,
        String scenario,
        CaseKind kind,
        String engine,
        String canonicalCaseId,
        String logicalCaseKey) implements ReportEvent {

    public CaseStartedEvent(String outcomeId, String feature, String scenario) {
        this(outcomeId, feature, scenario, null, null, outcomeId, "");
    }

    public CaseStartedEvent(String outcomeId, String feature, String scenario, CaseKind kind, String engine) {
        this(outcomeId, feature, scenario, kind, engine, outcomeId, "");
    }

    public CaseStartedEvent(String outcomeId, String feature, String scenario, CaseKind kind, String engine,
                            String canonicalCaseId) {
        this(outcomeId, feature, scenario, kind, engine, canonicalCaseId, "");
    }

    public CaseStartedEvent {
        if (canonicalCaseId == null || canonicalCaseId.isBlank()) {
            canonicalCaseId = outcomeId;
        }
        if (logicalCaseKey == null || logicalCaseKey.isBlank()) {
            logicalCaseKey = kind == null ? "" : CaseIdGenerator.logical(kind, feature, scenario);
        }
    }

    @Override
    public String type() {
        return "caseStarted";
    }
}
