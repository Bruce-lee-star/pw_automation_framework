package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

/**
 * L2 进行中信号（失败 / 跳过 / 重试）到报告层的统一事件。
 *
 * <p>与 {@link CaseFinishedEvent} 不同：这里记录引擎在用例执行过程中发出的信号，
 * 不改变用例绑定；{@code attempt} 仅对 RETRIED 有意义（从 2 起），其余为 0。
 * {@code reason} 已经过总线 ScrubGate 脱敏。</p>
 */
public record CaseSignalEvent(String outcomeId, Signal signal, int attempt, String reason)
        implements ReportEvent {

    public enum Signal { FAILED, SKIPPED, RETRIED }

    public CaseSignalEvent(String outcomeId, Signal signal, String reason) {
        this(outcomeId, signal, 0, reason);
    }

    public CaseSignalEvent {
        if (signal == null) {
            throw new IllegalArgumentException("signal must not be null");
        }
        if (reason == null) {
            reason = "";
        }
    }

    @Override
    public String type() {
        return switch (signal) {
            case FAILED -> "caseFailed";
            case SKIPPED -> "caseSkipped";
            case RETRIED -> "caseRetried";
        };
    }
}
