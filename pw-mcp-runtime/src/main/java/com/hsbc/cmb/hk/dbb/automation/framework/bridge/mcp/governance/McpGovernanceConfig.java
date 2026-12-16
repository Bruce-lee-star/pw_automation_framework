package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpBoundaries;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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

    /**
     * 待签核窗口（pending TTL）默认 30 分钟：人读完参数摘要再签核，往往要离开工位。
     *
     * <p>它与"授权（grant）有效期"是<b>两件事</b>：本值决定"人还有多久可以回来签核"，
     * 签核之后授权能活多久由 {@code pw approve --ttl} 决定（默认 5 分钟）。
     * 两者曾共用一个 2 分钟默认值，人在工位之外根本回不来。</p>
     */
    public static final int DEFAULT_PENDING_TTL_MILLIS = 1_800_000;

    /** 分发安装器与 doctor 共用的默认文件名；实际字面量由 {@link McpConfig} 统一持有。 */
    public static final String DEFAULT_AUDIT_FILE_NAME = McpConfig.DEFAULT_AUDIT_FILE_NAME;
    public static final String DEFAULT_APPROVAL_FILE_NAME = "mcp-approvals.json";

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
        //  只有「ASK 且真的要签核」才需要签名密钥：DENY / ALLOW 下审批文件只是留档，
        //  拿它当硬性前置会让"把写动作关掉"这个最常见的合规动作直接起不来桥。
        if (browserWritePolicy == BrowserWritePolicy.ASK
                && approvalFile != null
                && (approvalSigningKey == null || approvalSigningKey.isBlank())) {
            throw new IllegalArgumentException(
                    "approvalSigningKey is required when browserWrite=ASK and approvalFile is configured");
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
            //  四级回退的末级：没配置就落 OS 登录名，而不是拒绝启动。
            //  与 pw setup 写入桥脚本的默认值同一个来源，审计里的 principal 与 IDE 桥脚本一致；
            //  取不到（极少数无 user.name 的环境）才按缺配置失败。
            principal = userName();
        }
        if (principal == null) {
            throw new IllegalArgumentException("governance principal is required: -Dpw.mcp.governance.principal"
                    + " / PW_MCP_GOVERNANCE_PRINCIPAL / System.getProperty(\"user.name\")");
        }
        GovernanceBudget budget = new GovernanceBudget(
                positiveInt("pw.mcp.governance.maxCalls", "PW_MCP_GOVERNANCE_MAX_CALLS", 200),
                positiveInt("pw.mcp.governance.maxInputChars", "PW_MCP_GOVERNANCE_MAX_INPUT_CHARS",
                        McpBoundaries.MAX_INPUT_CHARS),
                positiveLong("pw.mcp.governance.maxExecutionMillis",
                        "PW_MCP_GOVERNANCE_MAX_EXECUTION_MILLIS", 120_000L));
        String policy = value("pw.mcp.governance.browserWrite", "PW_MCP_GOVERNANCE_BROWSER_WRITE");
        BrowserWritePolicy writePolicy = browserWritePolicy(
                "pw.mcp.governance.browserWrite", "PW_MCP_GOVERNANCE_BROWSER_WRITE",
                policy, BrowserWritePolicy.ASK);
        int ttl = positiveInt("pw.mcp.governance.approvalTtlMillis",
                "PW_MCP_GOVERNANCE_APPROVAL_TTL_MILLIS", DEFAULT_PENDING_TTL_MILLIS);
        String auditPath = value("pw.mcp.governance.auditFile", "PW_MCP_GOVERNANCE_AUDIT_FILE");
        String approvalPath = value("pw.mcp.governance.approvalFile", "PW_MCP_GOVERNANCE_APPROVAL_FILE");
        if (writePolicy == BrowserWritePolicy.ASK && approvalPath == null) {
            //  ASK 却没有审批文件：桥只能退回进程内存储，待签事项永远走不出这个进程，
            //  写动作等于永久卡死。这里直接失败，让 pw setup / 运维配置补齐。
            throw new IllegalArgumentException("browserWrite=ASK requires -D"
                    + "pw.mcp.governance.approvalFile / PW_MCP_GOVERNANCE_APPROVAL_FILE; "
                    + "run pw setup to generate the bridge script (it also writes the approval file and signing key), or set the policy to DENY explicitly");
        }
        String signingKey = null;
        if (approvalPath != null && writePolicy == BrowserWritePolicy.ASK) {
            signingKey = FileApprovalStore.configuredSigningSecret();
        }
        return new McpGovernanceConfig(sessionId, principal, budget, writePolicy, ttl,
                auditPath == null ? null : resolveGovernancePath(auditPath),
                approvalPath == null ? null : resolveGovernancePath(approvalPath), signingKey);
    }

    /** 末级回退：OS 登录名；空白视为取不到。 */
    private static String userName() {
        String name = System.getProperty("user.name");
        return name == null || name.isBlank() ? null : name.trim();
    }

    /**
     * 治理文件路径的唯一解析规则：只接受绝对路径。
     *
     * <p>旧实现把相对路径按 {@code -Dpw.root} 或 CWD 解析。IDE 启动桥时 CWD 是工程根，而人手工跑
     * {@code pw approve} 时 CWD 可能在别处：两条路径指向不同文件，命令返回 0 却永远不会被桥读到。
     * {@code pw setup} 本来就把绝对路径写进桥脚本，所以这里直接拒绝相对路径，不留"看起来能用"的歧义。</p>
     */
    public static Path resolveGovernancePath(String raw) {
        Path path = Path.of(raw.trim());
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("governance paths must be absolute: " + raw
                    + "; re-run pw setup (it writes absolute paths into the bridge script)");
        }
        return path.normalize();
    }

    /** 用户级运行时目录：默认 {@code ~/.pw}，可用 {@code PW_HOME} / {@code -Dpw.home} 覆盖。 */
    public static Path runtimeHome() {
        String property = System.getProperty("pw.home");
        String configured = property == null || property.isBlank() ? System.getenv("PW_HOME") : property;
        Path home = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".pw")
                : Path.of(configured.trim());
        return home.toAbsolutePath().normalize();
    }

    /** 本机审批签名密钥文件：{@code <runtimeHome>/approval.key}，桥与 CLI 共读，不进命令行与仓库。 */
    public static Path defaultSigningKeyFile() {
        return runtimeHome().resolve("approval.key");
    }

    public static final String AUDIT_CHAIN_KEY_FILE_PROPERTY = "pw.mcp.governance.auditChainKeyFile";
    public static final String AUDIT_CHAIN_KEY_FILE_ENV = "PW_MCP_GOVERNANCE_AUDIT_CHAIN_KEY_FILE";
    public static final String AUDIT_CHAIN_KEY_NAME = "audit.chain.key";
    public static final String AUDIT_CHAIN_ANCHOR_DIR_PROPERTY = "pw.mcp.governance.auditChainAnchorDir";
    public static final String AUDIT_CHAIN_ANCHOR_DIR_ENV = "PW_MCP_GOVERNANCE_AUDIT_CHAIN_ANCHOR_DIR";
    public static final String AUDIT_CHAIN_ANCHOR_DIR_NAME = "audit-chain-anchors";

    /**
     * 审计链锚点目录：按审计文件分开存，避免多个审计实例互相覆盖。
     *
     * <p>默认与链密钥同在用户级目录，但可用独立属性指到只读/受控挂载；
     * 能改审计文件但改不了这里的人，无法把整条链删回 legacy 或回滚到旧有效链。</p>
     */
    public static Path auditChainAnchorDir() {
        String raw = value(AUDIT_CHAIN_ANCHOR_DIR_PROPERTY, AUDIT_CHAIN_ANCHOR_DIR_ENV);
        return raw == null
                ? runtimeHome().resolve(AUDIT_CHAIN_ANCHOR_DIR_NAME)
                : resolveGovernancePath(raw);
    }

    /** 审计文件身份：规范化绝对路径的 SHA-256 前 16 字节，避免把本机路径写进锚点。 */
    public static String auditFileId(Path auditFile) {
        String path = Objects.requireNonNull(auditFile, "audit file")
                .toAbsolutePath().normalize().toString();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the audit chain", e);
        }
    }

    /** 单个审计文件对应的锚点文件。 */
    public static Path auditChainAnchorFile(Path auditFile) {
        return auditChainAnchorDir().resolve(auditFileId(auditFile) + ".anchor.json");
    }

    /**
     * 审计链密钥路径：显式配置 &gt; 用户级 {@code ~/.pw/audit.chain.key}。
     *
     * <p>绝不自动探测审计目录里的同名文件：能写审计目录的人就能种一个自己掌握的密钥并重算整条链。
     * 旧版本曾把密钥放在审计目录，升级后需显式设置
     * {@code -Dpw.mcp.governance.auditChainKeyFile=<旧路径>} 才能继续验旧链；默认位置由用户级
     * 目录独占，新部署也可指向只读挂载。</p>
     */
    public static Path auditChainKeyFile(Path auditFile) {
        String raw = value(AUDIT_CHAIN_KEY_FILE_PROPERTY, AUDIT_CHAIN_KEY_FILE_ENV);
        if (raw != null) {
            return resolveGovernancePath(raw);
        }
        return runtimeHome().resolve(AUDIT_CHAIN_KEY_NAME);
    }

    /**
     * 旧版把链密钥放在审计目录；升级后默认改到用户目录，验旧链会整份报链失败。
     *
     * <p>绝不自动回退到同目录密钥：能写审计目录的人就能换密钥重算链。这里只给可执行的显式配置提示，
     * 让 {@code pw audit} / {@code pw doctor} 把「密钥换位置了」和「链被篡改」区分开。</p>
     */
    public static String auditChainKeyMigrationHint(Path auditFile) {
        if (auditFile == null) {
            return null;
        }
        Path parent = auditFile.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            return null;
        }
        Path legacy = parent.resolve(AUDIT_CHAIN_KEY_NAME);
        if (!Files.isRegularFile(legacy)) {
            return null;
        }
        Path active = auditChainKeyFile(auditFile).toAbsolutePath().normalize();
        if (active.equals(legacy)) {
            return null;
        }
        return "legacy audit-chain key detected at " + legacy + "; verification now uses " + active
                + ". If this audit file was written by an older release, set -D"
                + AUDIT_CHAIN_KEY_FILE_PROPERTY + "=" + legacy
                + " and regenerate the summary (do not just copy the key into the audit directory).";
    }

    /**
     * 治理配置快照：启动时写进一个控制面审计事件，配置未变时不再重复。
     *
     * <p>只放安全相关且非凭据的值；签名密钥只记“配没配”，WebMCP 记录固定入口的风险分级，
     * 代码升级改变工具面时也会在下一次启动留下差异。</p>
     */
    public String governanceSnapshot() {
        return String.join(";",
                "browserWrite=" + browserWritePolicy.name(),
                "principal=" + principal,
                "approvalFile=" + (approvalFile == null ? "<unset>" : approvalFile),
                "auditFile=" + (auditFile == null ? "<unset>" : auditFile),
                "approvalTtlMillis=" + approvalTtlMillis,
                "maxCallsPerSession=" + budget.maxCallsPerSession(),
                "maxInputChars=" + budget.maxInputChars(),
                "maxExecutionMillis=" + budget.maxExecutionMillis(),
                "signingKey=" + (approvalSigningKey == null || approvalSigningKey.isBlank()
                        ? "<unset>" : "configured"),
                "webMcp=" + McpToolCatalog.webMcpSurface(),
                "outboundTestAllowLoopback=" + McpConfig.outboundTestAllowLoopback());
    }

    /**
     * 掩码 {@code toString()}：record 默认实现会把每个组件拼进输出，签名密钥因此进入日志、
     * 异常上下文与 debug dump。诊断只需要知道"配了没有"。
     */
    @Override
    public String toString() {
        return "McpGovernanceConfig[sessionId=" + sessionId
                + ", principal=" + principal
                + ", budget=" + budget
                + ", browserWritePolicy=" + browserWritePolicy
                + ", approvalTtlMillis=" + approvalTtlMillis
                + ", auditFile=" + auditFile
                + ", approvalFile=" + approvalFile
                + ", approvalSigningKey=" + (approvalSigningKey == null || approvalSigningKey.isBlank()
                        ? "<unset>" : "***") + ']';
    }

    /** 测试装配：显式 principal，写动作默认 ASK，审计到内存。 */
    public static McpGovernanceConfig testDefaults() {
        return new McpGovernanceConfig("test-session", "test-user",
                GovernanceBudget.unlimited(), BrowserWritePolicy.ASK, 120_000, null, null);
    }

    /**
     * 预检一份桥脚本里的治理值（{@code pw doctor} 用）：只看这份配置，不读当前进程环境。
     *
     * <p>IDE 启动的是脚本里那条命令，不是 doctor 自己的 shell。用进程环境判脚本会出现
     * "doctor 全绿、桥起不来"：脚本缺审批文件时进程里配了也没用，反之亦然。</p>
     */
    public static void validateBridgeScript(Map<String, String> properties) {
        Objects.requireNonNull(properties, "properties");
        String principal = properties.get("pw.mcp.governance.principal");
        if (principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("bridge script is missing -Dpw.mcp.governance.principal;"
                    + " re-run pw setup (or pass --principal)");
        }
        String rawPolicy = properties.get("pw.mcp.governance.browserWrite");
        BrowserWritePolicy policy = browserWritePolicy(
                "pw.mcp.governance.browserWrite", "PW_MCP_GOVERNANCE_BROWSER_WRITE",
                rawPolicy, BrowserWritePolicy.ASK);
        if (policy != BrowserWritePolicy.ASK) {
            //  DENY / ALLOW：审批文件只是留档（桥不消费授权），不需要签名密钥。
            //  这条组合必须能起得来——"把写动作关掉"是最常见的合规动作。
            return;
        }
        String approval = properties.get("pw.mcp.governance.approvalFile");
        if (approval == null || approval.isBlank()) {
            throw new IllegalArgumentException("browserWrite=ASK but the bridge script has no"
                    + " -Dpw.mcp.governance.approvalFile; re-run pw setup");
        }
        //  与 fromEnvironment 同口径：拒绝相对路径；文件尚未创建属于运行时状态，不由预检假设。
        resolveGovernancePath(approval);
        String inline = properties.get(FileApprovalStore.SIGNING_SECRET_PROPERTY);
        if (inline != null && !inline.isBlank()) {
            FileApprovalStore.requireSecret(inline);
            return;
        }
        String keyFile = properties.get(FileApprovalStore.SIGNING_KEY_FILE_PROPERTY);
        Path path = keyFile == null || keyFile.isBlank()
                ? defaultSigningKeyFile()
                : resolveGovernancePath(keyFile);
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("approval signing key is missing or unreadable: " + path
                    + " (re-run pw setup, or set -D" + FileApprovalStore.SIGNING_SECRET_PROPERTY + ")");
        }
        try {
            FileApprovalStore.requireSecret(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalArgumentException("approval signing key is unreadable: " + path, e);
        }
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
        int parsed;
        try {
            parsed = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid " + property + " / " + env + ": " + raw, e);
        }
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
        long parsed;
        try {
            parsed = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid " + property + " / " + env + ": " + raw, e);
        }
        if (parsed <= 0L) {
            throw new IllegalArgumentException(property + " must be positive: " + parsed);
        }
        return parsed;
    }

    private static BrowserWritePolicy browserWritePolicy(String property, String env,
                                                          String raw, BrowserWritePolicy fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return BrowserWritePolicy.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid " + property + " / " + env + ": " + raw
                    + " (expected ALLOW, ASK or DENY)", e);
        }
    }
}
