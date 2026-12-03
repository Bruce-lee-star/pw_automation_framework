package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * 工具风险等级：治理策略的最小通用语义，不携带任何浏览器或协议类型。
 */
public enum ToolRisk {

    /** 纯文本、无外部副作用。 */
    LOW,
    /** 本地计算 / 校验，可能读取受控输入但不改变外部环境。 */
    MEDIUM,
    /** 真实页面写入、批量执行或可能产生外部可见副作用。 */
    HIGH,
    /** 部署、发布、凭据、任意脚本等当前桥明确禁止的能力。 */
    CRITICAL;

    /** 当前等级是否达到或超过 {@code other}。 */
    public boolean atLeast(ToolRisk other) {
        return compareTo(other) >= 0;
    }
}
