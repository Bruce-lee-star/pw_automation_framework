package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLauncher;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code pw approve}：MCP 写动作的<b>人类签核入口</b>。
 *
 * <p>推荐用法是 {@code --pending <id>}：签名所需指纹直接来自桥写入的 pending 记录，
 * 人类只需确认“工具名 + 指纹”后签发。桥不会写可消费授权，签核文件里的 grant 必须由本命令
 * 用服务端配置的 HMAC 密钥签发。</p>
 *
 * <p>退出码：0 签核成功；1 参数非法；2 授权文件不可写；3 授权冲突或 pending 不存在。</p>
 */
final class ApproveCommand implements PwCommand {

    private static final String APPROVAL_FILE_PROPERTY = "pw.mcp.governance.approvalFile";
    private static final String APPROVAL_FILE_ENV = "PW_MCP_GOVERNANCE_APPROVAL_FILE";
    private static final String AUDIT_FILE_PROPERTY = "pw.mcp.governance.auditFile";
    /**
     * 授权（grant）默认有效期：5 分钟。
     *
     * <p>它与<b>待签核窗口</b>（pending TTL，桥侧 {@code pw.mcp.governance.approvalTtlMillis}，
     * 默认 30 分钟）是两件事：前者是"签完之后授权还能用多久"，后者是"人还有多久可以回来签"。
     * 两者曾共用同一个 2 分钟默认值，人在工位之外根本回不来。</p>
     */
    private static final int DEFAULT_TTL_MILLIS = 300_000;
    /** {@code --ttl} 上限：与待签核窗口默认同档，避免授权活得比请求本身还久。 */
    private static final int MAX_TTL_MILLIS = 1_800_000;

    @Override
    public String name() {
        return "approve";
    }

    @Override
    public String summary() {
        return "签核 MCP 写动作的审批授权（写入桥读取的审批文件）";
    }

    @Override
    public String usage() {
        return """
                用法：pw approve --pending <approvalId> [--signer <name>] [--file <path>] [--audit-file <path>] [--ttl <millis>]
                      pw approve --id <id> --tool <tool> --fingerprint <sha256> [--signer <name>] [--file <path>] [--audit-file <path>]

                审批必须由 humans 在 MCP 桥之外签发：
                  --pending <id>       从桥写入的 pending 读取工具名、参数摘要和指纹后签核（推荐）
                  --id <id>            手工指定授权 ID（需同时给 --tool 与 --fingerprint）
                  --tool <name>        被批准的工具名（如 perform_action）
                  --fingerprint <fp>   被批准那次调用的 64 位十六进制 SHA-256 指纹
                  --signer <name>      签核人（写进 grant 并参与签名；--pending 缺省取待签项携带的
                                       服务端 principal，手工签核缺省取当前系统用户名）

                  --file <path>        审批文件；缺省取 pw.mcp.governance.approvalFile /
                                       PW_MCP_GOVERNANCE_APPROVAL_FILE（未配置则拒绝，退出 2）
                  --audit-file <path>  签发审计文件；缺省复用桥配置 audit.dir 解析出的同一条链，
                                       其次取 pw.mcp.governance.auditFile / PW_MCP_GOVERNANCE_AUDIT_FILE
                  --ttl <millis>       授权有效期毫秒（默认 300000，上限 1800000）；
                                       不得超过待签核事项的剩余有效期，超出即报错（不静默截断）
                  --uses <n>           仅接受 1；授权始终一次性
                  --list               列出待签核事项与未过期授权后退出（不消费）
                  --allow-manual       显式允许 --id/--tool/--fingerprint 手工签核；
                                       仅供本地调试，生产应使用 --pending（默认拒绝）

                签名密钥只从服务端环境读取：pw.mcp.governance.approvalSigningKey /
                                       PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY，或
                                       pw.mcp.governance.approvalSigningKeyFile（默认 ~/.pw/approval.key）；
                                       不接受命令行参数。
                退出码：0 签核成功；1 参数非法；2 授权文件不可写；3 授权冲突或 pending 不存在
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("id", "tool", "fingerprint", "file", "audit-file", "ttl", "uses", "list",
                "pending", "signer", "allow-manual");

        boolean manual = options.has("id") || options.has("tool") || options.has("fingerprint");
        if (manual && (!options.flag("allow-manual") || options.has("pending"))) {
            err.println("manual approval is disabled by default: use --pending <approvalId> for"
                    + " a pending request written by the bridge; add --allow-manual only for local debugging");
            return PwCli.EXIT_USAGE;
        }

        Path file = approvalFile(options, err);
        if (file == null) {
            return PwCli.EXIT_INPUT;
        }
        FileApprovalStore store;
        try {
            store = new FileApprovalStore(file, FileApprovalStore.configuredSigningSecret());
        } catch (IllegalArgumentException e) {
            err.println("signing key is not configured: " + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
        long now = System.currentTimeMillis();

        if (options.flag("list")) {
            try {
                List<ApprovalPending> pendings = store.listPending(now);
                out.println("pw approve —— 待签核（" + pendings.size() + "）：");
                for (ApprovalPending pending : pendings) {
                    long remaining = pending.expiresAtMillis() - now;
                    out.println("  " + pending.approvalId() + "  " + pending.tool()
                            + "  fp=" + shortFingerprint(pending.requestFingerprint())
                            + "  到期=" + java.time.Instant.ofEpochMilli(pending.expiresAtMillis())
                            + "  剩余=" + (remaining / 1000L) + "s");
                    if (!pending.summary().isEmpty()) {
                        out.println("      参数：" + pending.summary());
                    }
                    out.println("      绑定主体：" + (pending.principal().isEmpty()
                            ? "-（旧 pending，无服务端 principal 绑定）" : pending.principal()));
                    out.println("      签核：pw approve --pending " + pending.approvalId()
                            + "（签核人默认取绑定主体；授权有效期默认 300000 ms，"
                            + "不得超过剩余 " + remaining + " ms）");
                }
                List<ApprovalGrant> grants = store.list(now);
                out.println("pw approve —— 未过期授权（" + grants.size() + "）：");
                for (ApprovalGrant grant : grants) {
                    out.println("  " + grant.approvalId() + "  " + grant.tool()
                            + "  fp=" + shortFingerprint(grant.requestFingerprint())
                            + "  剩余=" + grant.remainingUses()
                            + "  签核人=" + (grant.signer().isEmpty() ? "-" : grant.signer())
                            + "  到期=" + java.time.Instant.ofEpochMilli(grant.expiresAtMillis()));
                }
                return PwCli.EXIT_OK;
            } catch (IOException e) {
                err.println("approval file is unreadable: " + file + " (" + e.getMessage() + ")");
                return PwCli.EXIT_INPUT;
            }
        }

        if (manual) {
            err.println("warning: manual approval is not bound to a server-side pending principal;"
                    + " the grant is rejected if the signer differs from the bridge principal."
                    + " Use --pending in production.");
        }
        int ttl = options.intValue("ttl", DEFAULT_TTL_MILLIS, 1, MAX_TTL_MILLIS);
        options.intValue("uses", 1, 1, 1);

        ApprovalGrant grant;
        try {
            grant = options.has("pending") ? approvePending(options, store, ttl, now)
                    : approveManual(options, store, ttl, now, resolveSigner(options, ""));
        } catch (FileApprovalStore.TtlExceedsPendingWindowException e) {
            err.println("grant TTL exceeds the pending window: "
                    + e.requestedTtlMillis() + " ms > " + e.remainingMillis() + " ms remaining");
            err.println("use a smaller --ttl (for example " + Math.max(1L, e.remainingMillis())
                    + "), or ask the model to start a new call and approve its new pending request.");
            return PwCli.EXIT_FAILED;
        } catch (IllegalStateException e) {
            err.println("approval conflict: " + e.getMessage());
            return PwCli.EXIT_FAILED;
        } catch (IOException e) {
            err.println("approval file is unwritable: " + file + " (" + e.getMessage() + ")");
            return PwCli.EXIT_INPUT;
        }

        out.println("pw approve —— 已签核");
        out.println("  ID      ：" + grant.approvalId());
        out.println("  工具    ：" + grant.tool());
        out.println("  指纹    ：" + grant.requestFingerprint());
        out.println("  签核人  ：" + (grant.signer().isEmpty() ? "-" : grant.signer()));
        out.println("  次数    ：" + grant.remainingUses());
        out.println("  到期    ：" + java.time.Instant.ofEpochMilli(grant.expiresAtMillis()));
        out.println("  文件    ：" + file);
        Path auditFile = resolveAuditFile(options, err);
        if (auditFile == null) {
            return PwCli.EXIT_INPUT;
        }
        try {
            writeGrantAudit(auditFile, grant, now);
        } catch (IOException e) {
            rollbackGrant(store, grant, err);
            err.println("approval grant was revoked because audit write failed: " + e.getMessage());
            return PwCli.EXIT_FAILED;
        }
        out.println("  审计    ：" + auditFile);
        return PwCli.EXIT_OK;
    }

    /**
     * 把签发动作本身写进 HMAC 审计链：此前链上只有 ASK（请求）与带 approvalId 的 ALLOW（消费），
     * 没有"谁签发、签给哪个指纹"的证据，签发/消费缺口无从计算。
     */
    private static void writeGrantAudit(Path auditFile, ApprovalGrant grant, long now) throws IOException {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("auditphase", "approval-grant");
        metadata.put("signer", grant.signer());
        metadata.put("expiresAtMillis", Long.toString(grant.expiresAtMillis()));
        metadata.put("remainingUses", Integer.toString(grant.remainingUses()));
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(), now, "", grant.signer(), grant.tool(), "pw-approve",
                ToolRiskCatalog.riskOf(grant.tool()), GovernanceAction.APPROVAL_GRANTED,
                "approval granted out of band by " + grant.signer(), grant.approvalId(),
                true, "", 0, 0, 0L, grant.requestFingerprint(), "", metadata);
        try (JsonlAuditSink sink = new JsonlAuditSink(auditFile)) {
            sink.writeSync(event);
        }
    }

    /** 解析签发审计的目标链：显式参数 &gt; 进程属性 &gt; 桥配置 &gt; 环境变量/约定路径。 */
    private static Path resolveAuditFile(CliOptions options, PrintStream err) {
        Path root = ProjectRoot.locate();
        if (options.has("audit-file")) {
            return ProjectRoot.resolve(root, options.require("audit-file", "审计文件"));
        }
        String explicit = System.getProperty(AUDIT_FILE_PROPERTY);
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit.trim()).toAbsolutePath().normalize();
        }
        Path configPath = McpProjectHome.configFile(root);
        if (Files.isRegularFile(configPath)) {
            try {
                return McpLauncher.auditFileFromConfig(configPath);
            } catch (IOException | RuntimeException e) {
                err.println("cannot resolve bridge audit file from " + configPath + ": " + e.getMessage());
                return null;
            }
        }
        return AuditCommand.defaultAuditFile(root);
    }

    /** 审计写失败时撤销刚签发的 grant，不能让“签核失败”的退出码与仍然有效的授权并存。 */
    private static void rollbackGrant(FileApprovalStore store, ApprovalGrant grant, PrintStream err) {
        try {
            store.removeGrant(grant.approvalId());
        } catch (IOException rollback) {
            err.println("warning: failed to revoke grant " + grant.approvalId()
                    + " after audit failure: " + rollback.getMessage());
        }
    }

    /**
     * 签核人：{@code --signer} &gt; 待签项携带的服务端 principal &gt; 当前系统用户名。
     *
     * <p>它<b>参与 grant 的 HMAC</b>：签完再改文件里的名字，验签直接失败。
     * pending 绑定的 principal 必须原样保留：归一化或截断后无法与桥侧 principal 精确匹配，
     * 会让 {@code alice@corp.example} 这类合法主体永远签核失败。</p>
     */
    private static String resolveSigner(CliOptions options, String fallback) {
        String explicit = options.has("signer") ? options.require("signer", "签核人").trim() : "";
        String base = fallback == null ? "" : fallback.trim();
        String value = !explicit.isEmpty() ? explicit
                : (!base.isEmpty() ? base : System.getProperty("user.name", ""));
        String signer = value == null ? "" : value.trim();
        if (signer.isEmpty() || signer.length() > ApprovalGrant.MAX_SIGNER_CHARS
                || signer.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("--signer / pending principal 必须是非空、无控制字符且不超过 "
                    + ApprovalGrant.MAX_SIGNER_CHARS + " 字符的标识");
        }
        return signer;
    }

    private static String shortFingerprint(String fingerprint) {
        return fingerprint.length() <= 16 ? fingerprint : fingerprint.substring(0, 16) + "…";
    }

    private static ApprovalGrant approvePending(CliOptions options, FileApprovalStore store,
                                                int ttl, long now) throws IOException {
        if (options.has("id") || options.has("tool") || options.has("fingerprint")) {
            throw new IllegalArgumentException("--pending 不能与 --id/--tool/--fingerprint 同时使用");
        }
        String pendingId = options.require("pending", "待签核 ID");
        ApprovalPending pending = store.findPendingAnyState(pendingId).orElseThrow(
                () -> new IllegalStateException("approval pending not found: " + pendingId));
        String signer = resolveSigner(options, pending.principal());
        //  缺省 TTL 不在这里静默收敛到剩余窗口：那样"批了 5 分钟"实际只活几秒，
        //  审批人无从察觉。窗口不够时由存储层报错，CLI 给出可执行的改法。
        return store.approvePending(pendingId, ttl, now, signer);
    }

    private static ApprovalGrant approveManual(CliOptions options, FileApprovalStore store,
                                               int ttl, long now, String signer) throws IOException {
        String id = options.require("id", "approvalId");
        String tool = options.require("tool", "被批准的工具名");
        String fingerprint = options.require("fingerprint", "请求指纹");
        if (!fingerprint.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("--fingerprint 必须是 64 位十六进制 SHA-256");
        }
        ApprovalGrant grant = new ApprovalGrant(id, tool, fingerprint, now + ttl, 1, signer);
        store.grant(grant);
        return grant;
    }

    /**
     * 审批文件必须来自服务端配置，不接受 client 自声明——否则模型可以自己写一个授权文件。
     *
     * <p>与桥共用 {@link McpGovernanceConfig#resolveGovernancePath}，只接受绝对路径：
     * 相对路径会让人"签核成功"却写进桥不读的文件，命令返回 0 也没有任何效果。</p>
     */
    private static Path approvalFile(CliOptions options, PrintStream err) {
        String raw = options.has("file")
                ? options.require("file", "approval file path")
                : firstNonBlank(System.getProperty(APPROVAL_FILE_PROPERTY),
                        System.getenv(APPROVAL_FILE_ENV));
        if (raw == null || raw.isBlank()) {
            err.println("no approval file configured: use --file or set -D" + APPROVAL_FILE_PROPERTY
                    + " / " + APPROVAL_FILE_ENV
                    + "; approvals stay fail-closed and are never written where the bridge cannot read them");
            return null;
        }
        return McpGovernanceConfig.resolveGovernancePath(raw);
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
