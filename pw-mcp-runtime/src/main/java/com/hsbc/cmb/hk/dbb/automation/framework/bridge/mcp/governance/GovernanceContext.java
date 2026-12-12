package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

/** MCP 协议层携带的调用者上下文；值来自服务端配置，不接受 client 自声明。 */
public record GovernanceContext(String sessionId, String principal) {

    public static GovernanceContext unknown() {
        return new GovernanceContext("unknown-session", "unknown");
    }

    public GovernanceContext {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("principal is required");
        }
    }
}
