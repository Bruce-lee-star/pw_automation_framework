package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpBoundaries;

import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;

/**
 * MCP 治理服务端配置：只从系统属性或环境变量读取，MCP client 无法自授权。
 */
public record McpGovernanceConfig(
        String sessionId,
        String principal,
        GovernanceBudget budget,
        BrowserWritePolicy browserWritePolicy,
        int approvalTtlMillis,
        Path auditFile,
        Path approvalFile,
        String approvalSigningKey) {

    /** 旧签名兼容：未配置审批文件时退回进程内存储（仅测试/老调用方使用）。 */
    public McpGovernanceConfig(String sessionId, String principal, GovernanceBudget budget,
                               BrowserWritePolicy browserWritePolicy, int approvalTtlMillis,
                               Path auditFile) {
        this(sessionId, principal, budget, browserWritePolicy, approvalTtlMillis, auditFile,
                null, null);
    }

    /** 旧签名兼容：审批文件有值但未显式传签名密钥（仅测试装配）。 */
    public McpGovernanceConfig(String sessionId, String principal, GovernanceBudget budget,
                               BrowserWritePolicy browserWritePolicy, int approvalTtlMillis,
                               Path auditFile, Path approvalFile) {
        this(sessionId, principal, budget, browserWritePolicy, approvalTtlMillis, auditFile,
                approvalFile, null);
    }

    public enum BrowserWritePolicy {
        DENY, ASK, ALLOW
    }

    public McpGovernanceConfig {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("governance sessionId is required");
        }
        if (principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("governance principal is required");
        }
        if (budget == null) {
            throw new IllegalArgumentException("governance budget is required");
        }
        if (browserWritePolicy == null) {
            throw new IllegalArgumentException("browserWritePolicy is required");
        }
        if (approvalTtlMillis <= 0) {
            throw new IllegalArgumentException("approvalTtlMillis must be positive");
        }
        if (approvalFile != null && (approvalSigningKey == null || approvalSigningKey.isBlank())) {
            throw new IllegalArgumentException("approvalSigningKey is required when approvalFile is configured");
        }
    }

    /**
     * 生产装配：从受信任的服务端环境读取；principal 和 ASK 档的签名密钥缺失时启动即失败。
     */
    public static McpGovernanceConfig fromEnvironment() {
        return fromEnvironment(null);
    }

    /**
     * 生产装配（principal 可由调用方覆盖）。
     *
     * <p>覆盖值是 {@code pw setup --principal} 写进 IDE 桥脚本的那一份：桥由 IDE 启动，
     * shell 里的环境变量不一定传得到，预检/诊断读脚本时才需要把该值显式带进来。
     * 覆盖值为空时行为与 {@link #fromEnvironment()} 完全一致。</p>
     */
    public static McpGovernanceConfig fromEnvironment(String principalOverride) {
        String sessionId = value("pw.mcp.governance.session", "PW_MCP_GOVERNANCE_SESSION");
        if (sessionId == null) {
            sessionId = UUID.randomUUID().toString();
        }
        String principal = principalOverride == null || principalOverride.isBlank()
                ? value("pw.mcp.governance.principal", "PW_MCP_GOVERNANCE_PRINCIPAL")
                : principalOverride.trim();
        if (principal == null) {
            throw new IllegalArgumentException("governance principal is required: -Dpw.mcp.governance.principal"
                    + " / PW_MCP_GOVERNANCE_PRINCIPAL");
        }
        GovernanceBudget budget = new GovernanceBudget(
                positiveInt("pw.mcp.governance.maxCalls", "PW_MCP_GOVERNANCE_MAX_CALLS", 200),
                positiveInt("pw.mcp.governance.maxInputChars", "PW_MCP_GOVERNANCE_MAX_INPUT_CHARS",
                        McpBoundaries.MAX_INPUT_CHARS),
                positiveLong("pw.mcp.governance.maxExecutionMillis",
                        "PW_MCP_GOVERNANCE_MAX_EXECUTION_MILLIS", 120_000L));
        String policy = value("pw.mcp.governance.browserWrite", "PW_MCP_GOVERNANCE_BROWSER_WRITE");
        BrowserWritePolicy writePolicy = policy == null
                ? BrowserWritePolicy.ASK
                : BrowserWritePolicy.valueOf(policy.trim().toUpperCase(Locale.ROOT));
        int ttl = positiveInt("pw.mcp.governance.approvalTtlMillis",
                "PW_MCP_GOVERNANCE_APPROVAL_TTL_MILLIS", 120_000);
        String auditPath = value("pw.mcp.governance.auditFile", "PW_MCP_GOVERNANCE_AUDIT_FILE");
        String approvalPath = value("pw.mcp.governance.approvalFile", "PW_MCP_GOVERNANCE_APPROVAL_FILE");
        String signingKey = null;
        if (approvalPath != null && writePolicy == BrowserWritePolicy.ASK) {
            signingKey = FileApprovalStore.configuredSigningSecret();
        }
        return new McpGovernanceConfig(sessionId, principal, budget, writePolicy, ttl,
                auditPath == null ? null : Path.of(auditPath),
                approvalPath == null ? null : Path.of(approvalPath), signingKey);
    }

    /** 测试装配：显式 principal，写动作默认 ASK，审计到内存。 */
    public static McpGovernanceConfig testDefaults() {
        return new McpGovernanceConfig("test-session", "test-user",
                GovernanceBudget.unlimited(), BrowserWritePolicy.ASK, 120_000, null, null);
    }

    private static String value(String property, String env) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static int positiveInt(String property, String env, int fallback) {
        String raw = value(property, env);
        if (raw == null) {
            return fallback;
        }
        int parsed = Integer.parseInt(raw);
        if (parsed <= 0) {
            throw new IllegalArgumentException(property + " must be positive: " + parsed);
        }
        return parsed;
    }

    private static long positiveLong(String property, String env, long fallback) {
        String raw = value(property, env);
        if (raw == null) {
            return fallback;
        }
        long parsed = Long.parseLong(raw);
        if (parsed <= 0L) {
            throw new IllegalArgumentException(property + " must be positive: " + parsed);
        }
        return parsed;
    }
}
