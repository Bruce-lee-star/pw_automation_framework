package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp.McpOperations;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp.McpRequest;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** {@code pw mcp}：只解析二级参数，全部领域逻辑在 {@code cli.mcp} 子包。 */
final class McpCommand implements PwCommand {

    @Override
    public String name() {
        return "mcp";
    }

    @Override
    public String summary() {
        return "安装、切换、接入与诊断版本化 MCP Server";
    }

    @Override
    public String usage() {
        return "用法：pw mcp <install|use|init|doctor> [options]\n\n"
                + "install <version> --from <zip> [--expected-sha256 <sha>] [--force] [--set-current]\n"
                + "  把版本化分发包安装到 ~/.pw/mcp/versions/<version>；校验 SHA256SUMS 后原子落盘。\n"
                + "  --expected-sha256 必填，可传裸 hex 或 sha256:<hex>；禁止从待安装 zip 自算。\n"
                + "  --set-current 安装后立即切换。\n\n"
                + "use <version> [--local-only] [--repo <dir>]\n"
                + "  切换当前版本。默认同时更新业务仓 .pw-mcp/config.json 的版本与校验值；\n"
                + "  --local-only 只改 ~/.pw/mcp/current.version。\n\n"
                + "init --ide vscode [--repo <dir>] [--version <version>] [--checksum <sha>] [--force]\n"
                + "  生成 .pw-mcp/config.json，并安全合并 " + McpConfig.IDE_CONFIG_RELATIVE
                + " 的 mcpServers.pw。\n"
                + "  其他 server 不动；已有非稳定入口需 --force，并自动备份原文件。\n\n"
                + "doctor [--repo <dir>] [--config <file>] [--timeout <ms>]\n"
                + "  检查配置、版本、校验值、shim/PATH、Java、浏览器、目录权限与 IDE 配置，\n"
                + "  最后做一次 initialize/tools/list stdio 握手；不调用任何 tool。\n\n"
                + "通用：\n"
                + "  --repo <dir>     业务仓库根目录；缺省为当前项目根目录\n"
                + "  --force          覆盖同版本安装 / 覆盖框架模板 drift / 替换旧 IDE 入口\n\n"
                + "退出码：0 通过；1 用法错误；2 输入或冲突；3 执行失败；4 环境不就绪\n";
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        List<String> positionals = options.positionals();
        if (positionals.isEmpty()) {
            throw new IllegalArgumentException("必须指定 install、use、init 或 doctor");
        }
        String operation = positionals.get(0).trim().toLowerCase(Locale.ROOT);
        requireOptions(options, operation);
        requirePositionals(operation, positionals.size());

        Path root = options.has("repo")
                ? ProjectRoot.resolve(ProjectRoot.locate(), options.require("repo", "业务仓库根目录"))
                : ProjectRoot.locate();
        String version = positionals.size() > 1 ? positionals.get(1) : options.get("version");
        Path from = options.has("from")
                ? ProjectRoot.resolve(root, options.require("from", "MCP 分发 zip"))
                : null;
        Path config = options.has("config")
                ? ProjectRoot.resolve(root, options.require("config", "MCP 配置文件"))
                : null;

        McpRequest request = new McpRequest(operation, root, version, from,
                options.get("expected-sha256"), options.get("checksum"), options.flag("force"),
                options.flag("set-current"), options.flag("local-only"),
                options.getOr("ide", "vscode"), config,
                options.intValue("timeout", 10_000, 1_000, 120_000));
        return McpOperations.run(request, out, err);
    }

    private static void requireOptions(CliOptions options, String operation) {
        switch (operation) {
            case "install" -> options.requireOnly(
                    "repo", "from", "expected-sha256", "force", "set-current", "help");
            case "use" -> options.requireOnly("repo", "local-only", "help");
            case "init" -> options.requireOnly(
                    "repo", "ide", "version", "checksum", "force", "help");
            case "doctor" -> options.requireOnly("repo", "config", "timeout", "help");
            default -> throw new IllegalArgumentException("不支持的 mcp 操作：" + operation);
        }
    }

    private static void requirePositionals(String operation, int size) {
        int expected = "install".equals(operation) || "use".equals(operation) ? 2 : 1;
        if (size != expected) {
            throw new IllegalArgumentException(operation + " 需要 " + (expected - 1) + " 个位置参数");
        }
    }
}
