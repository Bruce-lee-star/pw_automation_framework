package com.hsbc.cmb.hk.dbb.automation.framework.report.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 单条执行轮次记录（{@code rerunFailingTestsCount} 重跑语义下的每轮结果）。
 *
 * <p>一个 {@link TestOutcome} 被重跑 N 次就有 N+1 条记录（attempt = 1..N+1），
 * 既供 index 报告"每轮成功/失败数"柱状图使用，也承载该轮完整证据快照
 * （{@link #outcome}），供重跑轮次生成独立的 feature / per-case 页面。
 * additive-only：旧 JSON 无 {@code attemptHistory} 字段时回退为
 * "按 attempt 次数 + 当前 result 推算"。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class AttemptRecord {

    /** 第几轮（1 = 首次执行）。 */
    private int attempt = 1;

    /** 该轮结果（枚举名，如 SUCCESS / FAILURE / ERROR / PENDING）。 */
    private String result;

    /** ISO-8601，该轮开始时刻（可缺省）。 */
    private String startTime;

    /** ISO-8601，该轮结束时刻（可缺省）。 */
    private String endTime;

    /** 毫秒，该轮耗时（可缺省，0 = 未知）。 */
    private long duration;

    /**
     * 该轮完整证据快照（步骤树、截图、API、日志、失败原因、trace/video/pageSource 等）。
     *
     * <p>快照自身的 {@code attemptHistory} 刻意置空，避免 JSON 无限递归；
     * 重跑轮次页面与 Feature 页均以此为准渲染。旧 JSON 无该字段时回退为轻量快照。</p>
     */
    private TestOutcome outcome;

    public int getAttempt() {
        return attempt;
    }

    public void setAttempt(int attempt) {
        this.attempt = attempt;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }

    public String getStartTime() {
        return startTime;
    }

    public void setStartTime(String startTime) {
        this.startTime = startTime;
    }

    public String getEndTime() {
        return endTime;
    }

    public void setEndTime(String endTime) {
        this.endTime = endTime;
    }

    public long getDuration() {
        return duration;
    }

    public void setDuration(long duration) {
        this.duration = duration;
    }

    public TestOutcome getOutcome() {
        return outcome;
    }

    public void setOutcome(TestOutcome outcome) {
        this.outcome = outcome;
    }
}
