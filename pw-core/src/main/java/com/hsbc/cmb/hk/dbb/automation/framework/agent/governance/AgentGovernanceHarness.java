package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * Agent 工具治理边界：所有 MCP 工具调用必须先经过 {@link #decide} 再进入业务适配器。
 *
 * <p>本契约只位于 pw-core，不依赖浏览器类型、Jackson 或 MCP SDK。实现负责组合策略引擎、
 * 审批存储与审计 sink；协议层不直接访问这些实现细节。</p>
 */
public interface AgentGovernanceHarness extends AutoCloseable {

    /** 未注入治理器时的唯一安全默认：拒绝全部工具调用。 */
    static AgentGovernanceHarness denyAll() {
        return DenyAllAgentGovernanceHarness.INSTANCE;
    }

    /** 对本次调用做决策；实现不得返回 {@code null}。 */
    GovernanceDecision decide(ToolCallRequest request);

    /** 记录一次已完成的工具调用；默认 no-op，生产实现必须落审计。 */
    default void audit(ToolCallAuditEvent event) {
        // no-op seam for tests and minimal hosts
    }

    @Override
    default void close() {
        // no-op by default
    }
}
