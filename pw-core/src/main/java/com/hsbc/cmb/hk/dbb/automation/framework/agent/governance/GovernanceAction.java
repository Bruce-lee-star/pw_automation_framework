package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * 治理决策动作。
 */
public enum GovernanceAction {

    /** 允许执行。 */
    ALLOW,
    /** 需要人工批准；在批准前不得执行。 */
    ASK,
    /** 明确拒绝执行。 */
    DENY,
    /**
     * 执行已提交但超过 deadline，<b>结果未知</b>。
     *
     * <p>单独成档而不是并进 {@link #DENY}：DENY 断言"动作没发生"，超时既不能断言发生、
     * 也不能断言没发生。并进 DENY 会让报表把"可能已生效"读成"已拦住"。</p>
     */
    TIMEOUT,
    /**
     * 客户端按 MCP 标准通知取消了在途调用：页面会话被关闭，但浏览器工具仍可用。
     *
     * <p>不与 TIMEOUT 合并：超时是"结果未知"，取消是"客户端主动中止"；也不与 RESET 合并：
     * 取消只放弃当前会话，下一次 open_page 可重建，不改变桥的能力集。</p>
     */
    CANCELLED,
    /**
     * 桥自身的状态变更：一次显式复位放弃了在途调用，并因此禁用了后续浏览器工具。
     *
     * <p>单独成档而不是并进 {@link #TIMEOUT}：超时是“某次调用没回来”，复位是“桥的能力集变了”。
     * 并进去会让报表把“能力被关闭”读成“一次调用超时”。</p>
     */
    RESET,
    /**
     * 服务端治理配置发生变更（例如 {@code browserWrite} 从 ASK 改成 ALLOW）。
     *
     * <p>这是控制面事件，不是工具调用；汇总器单列，不能混进“执行次数”或“未执行次数”。</p>
     */
    POLICY_CHANGE,
    /**
     * 人类在桥外签发了一次性审批授权（{@code pw approve}）。
     *
     * <p>这是控制面证据，不是工具调用：它记录"谁在什么时间为哪个指纹签发了哪个 approvalId"，
     * 让审计链同时具备签发与消费（携带 approvalId 的 ALLOW）两端，缺口可判。
     * 与 {@link #ALLOW} 合并会让"批了但没用"消失在报表里。</p>
     */
    APPROVAL_GRANTED,
    /**
     * 结果帧被 stdout 输出预算拒绝，客户端只看到 -32603。
     *
     * <p>这是控制面证据，不是一次新的工具决策；只表示预算拒绝，普通 I/O 交付失败另有分类。</p>
     */
    OUTPUT_REJECTED,
    /**
     * 结果帧已通过预算检查，但普通 stdout I/O 交付失败（管道关闭、写入失败、排队中断等）。
     *
     * <p>与 {@link #OUTPUT_REJECTED} 分开：前者是容量决策，后者是传输失败；合并会让审计报表
     * 把“被限流拒绝”误读成“连接断了”。</p>
     */
    OUTPUT_DELIVERY_FAILED;

    /** 是否允许进入实际工具执行。 */
    public boolean permitsExecution() {
        return this == ALLOW;
    }

    /** 是否为桥/客户端/服务端治理状态变更，而非一次工具调用决策。 */
    public boolean isControlPlane() {
        return this == CANCELLED || this == RESET || this == POLICY_CHANGE
                || this == APPROVAL_GRANTED
                || this == OUTPUT_REJECTED || this == OUTPUT_DELIVERY_FAILED;
    }
}
