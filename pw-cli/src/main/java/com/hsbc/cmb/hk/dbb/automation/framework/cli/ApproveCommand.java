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
 * <p>此前 ASK 策略只把 {@code approvalId} 回给模型，仓库里没有任何人类确认入口——
 * 模型自己把 ID 回填就等于自己批准自己，ASK 档实际不可用，只剩 ALLOW / DENY。
 * 本命令让签核发生在 MCP 桥之外的进程，且必须显式给出三项绑定：
 * <b>授权 ID、工具名、请求指纹</b>。三者缺一不可，避免"批一个动作、放行另一个动作"。</p>
 *
 * <p>授权写入文件（由 {@code -Dpw.mcp.governance.approvalFile} 或
 * {@code PW_MCP_GOVERNANCE_APPROVAL_FILE} 指定），桥进程读同一文件并原子消费。
 * 不指定路径时拒绝签发（fail-closed），不悄悄写到一个桥根本不读的地方。</p>
 *
 * <p>退出码：0 签核成功；1 参数非法；2 授权文件不可写；3 授权已存在或冲突。</p>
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
                用法：pw approve --id <approvalId> --tool <tool> --fingerprint <sha256> [options]

                审批必须由 humans 在 MCP 桥之外签发。三项绑定缺一不可：
                  --id <id>            桥在 ASK 决策里回给的 approvalId
                  --tool <name>        被批准的工具名（如 perform_action）
                  --fingerprint <fp>   被批准那次调用的请求指纹（ToolCallRequest.fingerprint()）

                  --file <path>        审批文件；缺省取 pw.mcp.governance.approvalFile /
                                       PW_MCP_GOVERNANCE_APPROVAL_FILE（未配置则拒绝，退出 2）
                  --ttl <millis>       有效期毫秒（默认 120000）
                  --uses <n>           可消费次数（默认 1）
                  --list               列出未过期授权后退出（不消费）

                退出码：0 签核成功；1 参数非法；2 授权文件不可写；3 授权已存在或冲突
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("id", "tool", "fingerprint", "file", "ttl", "uses", "list");

        Path file = approvalFile(options, err);
        if (file == null) {
            return PwCli.EXIT_INPUT;
        }
        FileApprovalStore store = new FileApprovalStore(file);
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

        String id = options.require("id", "approvalId");
        String tool = options.require("tool", "被批准的工具名");
        String fingerprint = options.require("fingerprint", "请求指纹");
        int ttl = options.intValue("ttl", DEFAULT_TTL_MILLIS, 1, Integer.MAX_VALUE);
        int uses = options.intValue("uses", 1, 1, 100);

        ApprovalGrant grant = new ApprovalGrant(id, tool, fingerprint, now + ttl, uses);
        try {
            store.grant(grant);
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
