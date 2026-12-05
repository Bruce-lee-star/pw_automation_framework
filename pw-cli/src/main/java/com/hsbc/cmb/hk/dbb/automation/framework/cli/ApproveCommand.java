package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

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
    private static final int DEFAULT_TTL_MILLIS = 120_000;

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
                用法：pw approve --pending <approvalId> [--file <path>] [--ttl <millis>]
                      pw approve --id <id> --tool <tool> --fingerprint <sha256> [--file <path>]

                审批必须由 humans 在 MCP 桥之外签发：
                  --pending <id>       从桥写入的 pending 读取工具名和指纹后签核（推荐）
                  --id <id>            手工指定授权 ID（需同时给 --tool 与 --fingerprint）
                  --tool <name>        被批准的工具名（如 perform_action）
                  --fingerprint <fp>   被批准那次调用的 64 位十六进制 SHA-256 指纹

                  --file <path>        审批文件；缺省取 pw.mcp.governance.approvalFile /
                                       PW_MCP_GOVERNANCE_APPROVAL_FILE（未配置则拒绝，退出 2）
                  --ttl <millis>       有效期毫秒（默认 120000，不得超过 pending 剩余有效期）
                  --uses <n>           仅接受 1；授权始终一次性
                  --list               列出未过期授权后退出（不消费）

                签名密钥只从服务端环境读取：pw.mcp.governance.approvalSigningKey /
                                       PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY；不接受命令行参数。
                退出码：0 签核成功；1 参数非法；2 授权文件不可写；3 授权冲突或 pending 不存在
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("id", "tool", "fingerprint", "file", "ttl", "uses", "list", "pending");

        Path file = approvalFile(options, err);
        if (file == null) {
            return PwCli.EXIT_INPUT;
        }
        FileApprovalStore store;
        try {
            store = new FileApprovalStore(file, FileApprovalStore.configuredSigningSecret());
        } catch (IllegalArgumentException e) {
            err.println("签名密钥未配置：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
        long now = System.currentTimeMillis();

        if (options.flag("list")) {
            try {
                List<ApprovalGrant> grants = store.list(now);
                out.println("pw approve —— 未过期授权（" + grants.size() + "）：");
                for (ApprovalGrant grant : grants) {
                    out.println("  " + grant.approvalId() + "  " + grant.tool()
                            + "  fp=" + grant.requestFingerprint()
                            + "  剩余=" + grant.remainingUses()
                            + "  到期=" + java.time.Instant.ofEpochMilli(grant.expiresAtMillis()));
                }
                return PwCli.EXIT_OK;
            } catch (IOException e) {
                err.println("审批文件不可读：" + file + "（" + e.getMessage() + "）");
                return PwCli.EXIT_INPUT;
            }
        }

        int ttl = options.intValue("ttl", DEFAULT_TTL_MILLIS, 1, DEFAULT_TTL_MILLIS);
        options.intValue("uses", 1, 1, 1);

        ApprovalGrant grant;
        try {
            grant = options.has("pending") ? approvePending(options, store, ttl, now)
                    : approveManual(options, store, ttl, now);
        } catch (IllegalStateException e) {
            err.println("授权冲突：" + e.getMessage());
            return PwCli.EXIT_FAILED;
        } catch (IOException e) {
            err.println("审批文件不可写：" + file + "（" + e.getMessage() + "）");
            return PwCli.EXIT_INPUT;
        }

        out.println("pw approve —— 已签核");
        out.println("  ID      ：" + grant.approvalId());
        out.println("  工具    ：" + grant.tool());
        out.println("  指纹    ：" + grant.requestFingerprint());
        out.println("  次数    ：" + grant.remainingUses());
        out.println("  到期    ：" + java.time.Instant.ofEpochMilli(grant.expiresAtMillis()));
        out.println("  文件    ：" + file);
        return PwCli.EXIT_OK;
    }

    private static ApprovalGrant approvePending(CliOptions options, FileApprovalStore store,
                                                int ttl, long now) throws IOException {
        if (options.has("id") || options.has("tool") || options.has("fingerprint")) {
            throw new IllegalArgumentException("--pending 不能与 --id/--tool/--fingerprint 同时使用");
        }
        return store.approvePending(options.require("pending", "待签核 ID"), ttl, now);
    }

    private static ApprovalGrant approveManual(CliOptions options, FileApprovalStore store,
                                               int ttl, long now) throws IOException {
        String id = options.require("id", "approvalId");
        String tool = options.require("tool", "被批准的工具名");
        String fingerprint = options.require("fingerprint", "请求指纹");
        if (!fingerprint.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("--fingerprint 必须是 64 位十六进制 SHA-256");
        }
        ApprovalGrant grant = new ApprovalGrant(id, tool, fingerprint, now + ttl, 1);
        store.grant(grant);
        return grant;
    }

    /** 审批文件必须来自服务端配置，不接受 client 自声明——否则模型可以自己写一个授权文件。 */
    private static Path approvalFile(CliOptions options, PrintStream err) {
        String raw = options.has("file")
                ? options.require("file", "审批文件路径")
                : firstNonBlank(System.getProperty(APPROVAL_FILE_PROPERTY),
                        System.getenv(APPROVAL_FILE_ENV));
        if (raw == null || raw.isBlank()) {
            err.println("未指定审批文件：请用 --file 或配置 -D" + APPROVAL_FILE_PROPERTY
                    + " / " + APPROVAL_FILE_ENV
                    + "；不配置就无法签核（fail-closed，不会写到桥不读的地方）");
            return null;
        }
        Path path = Path.of(raw.trim());
        return path.isAbsolute() ? path.normalize() : ProjectRoot.locate().resolve(path).normalize();
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
