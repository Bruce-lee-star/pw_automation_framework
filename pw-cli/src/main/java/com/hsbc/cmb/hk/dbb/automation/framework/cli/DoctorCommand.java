package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSummary;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code pw doctor}：把"跑不起来"的原因提前到执行之前。
 *
 * <p>判定分两级：<b>阻塞</b>（缺依赖、JDK 过低、显式配置却不可用）决定退出码 4；
 * <b>提醒</b>（未配 MCP 白名单、未配审计文件、未生成启动脚本）只影响某条链路，
 * 不影响 {@code pw run}，因此不阻塞——把提醒也算成失败，会让"只想跑用例"的人天天面对红灯。</p>
 *
 * <p>预检不改变环境：不建目录、不启动浏览器、不实例化宿主类（{@code Class.forName(..., false, ...)}）。</p>
 */
final class DoctorCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单项检查的结论级别。 */
    enum Level {
        OK, WARN, BLOCKER
    }

    /** 单项检查。 */
    record Check(Level level, String name, String detail) {
    }

    @Override
    public String name() {
        return "doctor";
    }

    @Override
    public String summary() {
        return "环境与配置预检（不就绪时退出码 4）";
    }

    @Override
    public String usage() {
        return """
                用法：pw doctor [--json]

                检查 JDK、~/.pw/lib、浏览器渠道、MCP 来源白名单、浏览器宿主类、
                治理配置与审计目录、审计链密钥/锚点、WebMCP 开关、mcp-server.cmd、
                业务页面文案（语言 / 文件 / 键数）。
                阻塞项（缺依赖 / 显式配置不可用）→ 退出码 4；提醒项不阻塞。
                预检不启动浏览器、不创建目录。

                  --json   输出机器可读结果（CI 消费）
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("json");
        Path root = ProjectRoot.locate();
        DoctorFacts facts = DoctorFacts.inspect(root);
        return report(facts, options.flag("json"), out);
    }

    /** 判定 + 渲染（测试入口）。 */
    static int report(DoctorFacts facts, boolean json, PrintStream out) {
        List<Check> checks = evaluate(facts);
        long blockers = checks.stream().filter(c -> c.level() == Level.BLOCKER).count();
        long warnings = checks.stream().filter(c -> c.level() == Level.WARN).count();

        if (json) {
            out.println(toJson(facts, checks, blockers, warnings));
        } else {
            printText(facts, checks, blockers, warnings, out);
        }
        return blockers > 0 ? PwCli.EXIT_ENVIRONMENT : PwCli.EXIT_OK;
    }

    static List<Check> evaluate(DoctorFacts facts) {
        List<Check> checks = new ArrayList<>();

        checks.add(facts.jdkFeature() >= 21
                ? new Check(Level.OK, "JVM", facts.jdkVersion())
                : new Check(Level.BLOCKER, "JVM", facts.jdkVersion() + "（框架要求 JDK 21+）"));

        if (!facts.libPresent()) {
            checks.add(new Check(Level.BLOCKER, "构建产物",
                    "缺少 " + ProjectRoot.libDir() + "（先执行 install.cmd，"
                            + "或 mvn -o -B -pl pw-cli -am -DskipTests package 后再手工安装）"));
        } else {
            checks.add(new Check(Level.OK, "构建产物",
                    facts.dependencyCount() + " 个依赖，构建于 " + facts.libBuiltAt()));
        }
        if (!facts.missingModuleJars().isEmpty()) {
            checks.add(new Check(Level.BLOCKER, "模块 jar",
                    "缺少：" + String.join(", ", facts.missingModuleJars()) + "（重新执行 install.cmd）"));
        }

        String channelName = "浏览器渠道";
        if (facts.channelProblem() != null) {
            checks.add(new Check(Level.BLOCKER, channelName, facts.channelProblem()));
        } else if (facts.channelWarning() != null) {
            String prefix = facts.channel().isEmpty() ? "未指定 → " : facts.channelSummary() + " → ";
            checks.add(new Check(Level.WARN, channelName, prefix + facts.channelWarning()));
        } else {
            checks.add(new Check(Level.OK, channelName, facts.channelSummary()));
        }

        checks.add(facts.approvedOrigins().isEmpty()
                ? new Check(Level.WARN, "MCP 来源白名单",
                        "未配置 pw.mcp.approved.origins / PW_MCP_APPROVED_ORIGINS："
                                + "IDE 桥的 check 工具会 fail-closed 拒绝（不影响 pw run）")
                : new Check(Level.OK, "MCP 来源白名单", String.join(", ", facts.approvedOrigins())));

        if (!facts.browserHostConfigured()) {
            checks.add(new Check(Level.WARN, "浏览器宿主",
                    "未配置 -Dpw.mcp.browser：浏览器类 MCP 工具不可用（仅影响 IDE 桥）"));
        } else if (facts.browserHostProblem() != null) {
            checks.add(new Check(Level.BLOCKER, "浏览器宿主", facts.browserHostProblem()));
        } else {
            checks.add(new Check(Level.OK, "浏览器宿主", facts.browserHostClass()));
        }

        if (facts.governanceProblem() != null) {
            String hint = facts.governanceProblem().contains("principal")
                    ? "（用 pw setup --principal <name> 写入桥脚本，或设置 PW_MCP_GOVERNANCE_PRINCIPAL）"
                    : "";
            checks.add(new Check(Level.BLOCKER, "治理配置", facts.governanceProblem() + hint));
        } else {
            checks.add(new Check(Level.OK, "治理配置", "browserWrite=" + facts.browserWritePolicy()));
        }

        checks.add(facts.outboundTestAllowLoopback()
                ? new Check(Level.WARN, "出站回环开关",
                        "-Dpw.mcp.outbound.testAllowLoopback=true 仅供本机测试；生产 MCP 配置严禁设置")
                : new Check(Level.OK, "出站回环开关", "未开启（生产默认）"));

        if (facts.auditProblem() != null) {
            checks.add(new Check(Level.BLOCKER, "审计文件", facts.auditProblem()));
        } else if (facts.auditFile() == null) {
            checks.add(new Check(Level.WARN, "审计文件",
                    "未配置 pw.mcp.governance.auditFile：审计只写 stderr，pw audit 无文件可读"));
        } else if (facts.auditNote() != null) {
            checks.add(new Check(Level.WARN, "审计文件", facts.auditSummary() + "：" + facts.auditNote()));
        } else {
            checks.add(new Check(Level.OK, "审计文件", facts.auditSummary()));
        }

        checks.add(auditChainKeyCheck(facts.auditFile()));
        checks.add(auditChainAnchorCheck(facts.auditFile()));
        checks.add(auditGapCheck(facts.auditFile()));

        checks.add(new Check(Level.OK, "WebMCP",
                facts.webMcpEnabled() ? "已开启（启动参数追加 --enable-features=WebMCP）" : "未开启（默认）"));

        checks.add(facts.mcpScriptPresent()
                ? new Check(Level.OK, "IDE 桥脚本", facts.mcpScript().toString())
                : new Check(Level.WARN, "IDE 桥脚本",
                        "未找到 " + facts.mcpScript() + "（运行 pw setup 生成 IDE 注册用的启动脚本）"));

        checks.add(pageNlsCheck(facts.pageNls()));

        return List.copyOf(checks);
    }

    /**
     * 业务页面文案：报"语言 / 文件 / 键数"，让"脚本里写了目录但查不到 key"在跑用例之前就暴露。
     *
     * <p>永不阻塞：这份表只是数据源，缺了它桥照样起、用例照样跑，只是 {@code nls} 工具查不到东西。
     * 但<b>指了目录却不存在</b>要按 WARN 报出来——那是配置错，不是"暂时没数据"。</p>
     */
    /** 最近审计文件的 intent/result 缺口：启动前就能看到 unknownOutcome，而不是等事后审报告。 */
    private static Check auditGapCheck(Path auditFile) {
        if (auditFile == null || !Files.isRegularFile(auditFile)) {
            return new Check(Level.OK, "审计缺口", "没有可读取的审计文件，暂无历史缺口可核对");
        }
        try {
            AuditSummary summary = AuditSummary.read(auditFile);
            long gaps = summary.auditGaps();
            return gaps == 0
                    ? new Check(Level.OK, "审计缺口", "intent/result 已按 callId 配对，无 unknownOutcome")
                    : new Check(Level.WARN, "审计缺口",
                            gaps + " 条 intent 没有配对 result（unknownOutcome）；运行 pw audit 查看明细");
        } catch (IOException | RuntimeException e) {
            return new Check(Level.WARN, "审计缺口", "无法读取审计文件：" + e.getMessage());
        }
    }

    /** 链密钥位置与权限：同目录或过宽权限都会削弱“审计防篡改”的可信度。 */
    private static Check auditChainKeyCheck(Path auditFile) {
        if (auditFile == null) {
            return new Check(Level.WARN, "审计链密钥", "未配置审计文件；审计只写 stderr，不启用文件链");
        }
        String migrationHint = McpGovernanceConfig.auditChainKeyMigrationHint(auditFile);
        if (migrationHint != null) {
            return new Check(Level.WARN, "审计链密钥", migrationHint);
        }
        Path key = McpGovernanceConfig.auditChainKeyFile(auditFile).toAbsolutePath().normalize();
        if (!Files.isRegularFile(key)) {
            return new Check(Level.OK, "审计链密钥", "首次写审计时生成：" + key);
        }
        Path auditParent = auditFile.toAbsolutePath().normalize().getParent();
        if (auditParent != null && auditParent.equals(key.getParent())) {
            return new Check(Level.WARN, "审计链密钥",
                    "与审计文件同目录；建议设置 -D" + McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY
                            + " 指向用户目录或只读挂载：" + key);
        }
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(key);
            if (permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_READ)
                    || permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                return new Check(Level.WARN, "审计链密钥",
                        "权限过宽，应仅属主可读写：" + key);
            }
        } catch (UnsupportedOperationException e) {
            // Windows / ACL 文件系统没有 POSIX 权限视图，交由文件系统 ACL 管理。
            return new Check(Level.OK, "审计链密钥", key + "（文件系统 ACL）");
        } catch (IOException e) {
            return new Check(Level.WARN, "审计链密钥", "无法读取权限：" + key + "（" + e.getMessage() + "）");
        }
        return new Check(Level.OK, "审计链密钥", key.toString());
    }

    /** 链锚点位置：缺失表示尚未写审计，位于审计目录内则防回滚能力被削弱。 */
    private static Check auditChainAnchorCheck(Path auditFile) {
        if (auditFile == null) {
            return new Check(Level.WARN, "审计链锚点", "未配置审计文件；不启用文件链锚点");
        }
        Path anchor = McpGovernanceConfig.auditChainAnchorFile(auditFile)
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(anchor)) {
            return new Check(Level.OK, "审计链锚点", "首次写审计时生成：" + anchor);
        }
        Path auditParent = auditFile.toAbsolutePath().normalize().getParent();
        if (auditParent != null && anchor.startsWith(auditParent)) {
            return new Check(Level.WARN, "审计链锚点",
                    "锚点在审计目录内；建议设置 -D" + McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY
                            + " 指向独立受控目录：" + anchor);
        }
        return new Check(Level.OK, "审计链锚点", anchor.toString());
    }

    private static Check pageNlsCheck(DoctorFacts.PageNlsFacts pageNls) {
        if (pageNls.problem() != null) {
            String detail = pageNls.summary() + "\n问题：" + pageNls.problem()
                    + "\n文件：" + joinFiles(pageNls.files())
                    + "\n目录：" + joinDirs(pageNls.dirs())
                    + (pageNls.languages().isEmpty() ? ""
                    : "\n语言：" + String.join(", ", pageNls.languages()));
            if (!pageNls.available()) {
                detail += "\n桥当前没有可用文案；建目录或在 pw setup --page-nls-dir 改正";
            }
            return new Check(Level.WARN, "页面文案", detail);
        }
        if (!pageNls.available() && pageNls.dirs().isEmpty()) {
            //  没配过就不打扰：框架仓自身本来就没有业务文案表，这里报 WARN 只会训练人忽略红灯。
            return new Check(Level.OK, "页面文案",
                    "未配置（nls 工具返回 available:false；业务仓用 pw setup 生成脚本即自动带上目录）");
        }
        if (!pageNls.available()) {
            return new Check(Level.WARN, "页面文案", "未加载到业务 NLS（" + pageNls.source()
                    + "）：把当前功能的文案表放进 requirements/nls，"
                    + "或用 pw setup --page-nls-dir 指定，页面元素就查得到 key");
        }
        String detail = pageNls.summary() + "\n文件：" + joinFiles(pageNls.files())
                + "\n目录：" + joinDirs(pageNls.dirs())
                + "\n语言：" + String.join(", ", pageNls.languages());
        if (pageNls.conflicts() > 0) {
            return new Check(Level.WARN, "页面文案", detail
                    + "\n" + pageNls.conflicts()
                    + " 处同键不同值（按目录参数顺序、目录内文件名顺序优先）；用 nls op=list 看明细");
        }
        return new Check(Level.OK, "页面文案", detail);
    }

    /** 生效的文件名：最多列 6 个，剩下的只报个数（业务仓按功能分文件，列表本身会很长）。 */
    private static String joinFiles(List<String> files) {
        if (files.isEmpty()) {
            return "（无）";
        }
        int shown = Math.min(6, files.size());
        String text = String.join(", ", files.subList(0, shown));
        return files.size() > shown ? text + " 等 " + files.size() + " 个" : text;
    }

    private static String joinDirs(List<Path> dirs) {
        if (dirs.isEmpty()) {
            return "（运行时默认 requirements/nls → src/test/resources/nls）";
        }
        List<String> texts = new ArrayList<>(dirs.size());
        for (Path dir : dirs) {
            texts.add(dir.toString());
        }
        return String.join(" ; ", texts);
    }

    private static void printText(DoctorFacts facts, List<Check> checks, long blockers, long warnings,
                                  PrintStream out) {
        out.println("pw doctor —— 环境与配置预检");
        out.println("  根目录：" + facts.root());
        for (Check check : checks) {
            // 不用 printf 对齐：中文按显示宽度算两列，%-Ns 会让每一行都错位。
            out.println("  [" + check.level() + "] " + check.name() + "：" + firstLine(check.detail()));
            String rest = tail(check.detail());
            if (!rest.isEmpty()) {
                out.println("        " + rest.replace("\n", "\n        "));
            }
        }
        out.println();
        out.println("  结论：" + blockers + " 项阻塞，" + warnings + " 项提醒");
        if (blockers > 0) {
            out.println("  下一步：按上面的阻塞项逐条处理；不确定就先跑 pw setup 生成启动脚本与配置片段。");
        } else if (warnings > 0) {
            out.println("  下一步：可以运行 pw run / pw gen；桥相关的能力按提醒项补齐。");
        } else {
            out.println("  下一步：环境就绪，直接 pw run 或 pw flow。");
        }
    }

    private static String toJson(DoctorFacts facts, List<Check> checks, long blockers, long warnings) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("ready", blockers == 0);
        root.put("blockers", blockers);
        root.put("warnings", warnings);
        root.put("projectRoot", facts.root().toString());
        ArrayNode array = root.putArray("checks");
        for (Check check : checks) {
            ObjectNode node = array.addObject();
            node.put("level", check.level().name());
            node.put("name", check.name());
            node.put("detail", check.detail());
        }
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render doctor report", e);
        }
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    private static String tail(String text) {
        int newline = text.indexOf('\n');
        return newline < 0 ? "" : text.substring(newline + 1);
    }
}
