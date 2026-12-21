package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;

/**
 * 用例结束后的产物回填事件（已脱敏的完整 outcome 快照）。
 *
 * <p>存在理由：HAR / 录屏等产物只能在 {@code BrowserContext.close()} 之后完整落盘，
 * 晚于 {@link CaseFinishedEvent} 实时写 per-case JSON 的时机。该事件让本地 sink 能
 * 用最新 session 快照重写 JSON 真相源，避免"HTML 有链接、JSON 没字段"。
 *
 * <p>不改变用例身份、结果或生命周期；只是把晚到产物写回已有的 outcome。
 */
public record CaseOutcomeUpdatedEvent(TestOutcome outcome, String artifact) implements ReportEvent {

    public CaseOutcomeUpdatedEvent {
        if (outcome == null) {
            throw new IllegalArgumentException("outcome must not be null");
        }
        if (artifact == null || artifact.isBlank()) {
            throw new IllegalArgumentException("artifact must not be blank");
        }
    }

    @Override
    public String type() {
        return "caseOutcomeUpdated";
    }
}
