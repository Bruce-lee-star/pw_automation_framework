package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp.McpOperations;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp.McpPrintOperation;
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
        return "Install, switch, wire up and diagnose a versioned MCP server";
    }

    @Override
    public String usage() {
        return "Usage: pw mcp <setup|install|use|init|browser|doctor|print> [options]\n\n"
                + "setup [<version>] [--from <zip>] [--repo <dir>] [--portable] [--ide none]\n"
                + "  One-shot onboarding: install (when --from is given) -> switch version -> config and client entry -> doctor.\n"
                + "  --ide none installs the package and writes the repo config; the client definition still lands in <state>/mcp.json.\n"
                + "  Stops at the first failure and propagates its exit code.\n\n"
                + "print [--repo <dir>] [--format shim|java]\n"
                + "  Print a client-neutral stdio definition (command/args) to paste into Cursor, Claude Desktop,\n"
                + "  VS Code, IntelliJ IDEA or any other MCP client. stdout carries JSON only; notes go to stderr.\n"
                + "  The same JSON is written to <state>/mcp.json, so the client definition never enters the repo.\n"
                + "  Default shim form points at ~/.pw/mcp/bin/pw-mcp.cmd and follows version switches.\n"
                + "  --format java emits an absolute java path plus @launcher.args: use it when the client runs on\n"
                + "  the JVM and cannot spawn a .cmd; it needs no PATH and tolerates spaces in paths.\n\n"
                + "init --ide vscode|none [--repo <dir>] [--version <version>] [--checksum <sha>] [--force] [--portable]\n"
                + "  Write config.json under the per-repo state home (~/.pw/projects/<repo>-<hash>/). With --ide vscode it also merges servers.pw into\n"
                + "  <state>/mcp.json (the artifact every client imports); --ide none writes the config only, and the client definition is still written to <state>/mcp.json.\n"
                + "  The IDE entry defaults to the ${userHome} form (no PATH dependency, no hard-coded drive); --portable writes pw-mcp.\n"
                + "  Other servers are left untouched; a non-stable existing entry requires --force and is backed up first.\n"
                + "  If the config is missing, the first server start inside an IDE generates the same safe defaults.\n\n"
                + "browser on --origin <https://host[:port]> [--repo <dir>] [--ide none]\n"
                + "  Create config.browser.json next to it, with its own origins/audit/approval dirs.\n"
                + "  By default it also adds servers.pw-browser to <state>/mcp.json; --ide none writes the profile only,\n"
                + "  and pw mcp print still emits both servers into <state>/mcp.json.\n"
                + "  origin must not carry a path, wildcard or query string.\n\n"
                + "install <version> --from <zip> [--expected-sha256 <sha>] [--force] [--set-current]\n"
                + "  Install a versioned distribution into ~/.pw/mcp/versions/<version>; verifies SHA256SUMS, writes atomically.\n"
                + "  Without --expected-sha256 the <zip>.sha256 sidecar is read; deriving it from the zip is refused.\n"
                + "  --set-current switches to it right after install.\n\n"
                + "use <version> [--local-only] [--repo <dir>]\n"
                + "  Switch the current version. By default it also updates version and checksum in the repo config;\n"
                + "  --local-only touches ~/.pw/mcp/current.version only.\n\n"
                + "doctor [--repo <dir>] [--config <file>] [--timeout <ms>]\n"
                + "  Check config, version, checksum, shim/PATH, Java, browser, directory permissions and the client definition,\n"
                + "  then run one initialize/tools/list stdio handshake. No tool is invoked.\n\n"
                + "Common:\n"
                + "  --repo <dir>     repo root; defaults to the current project root\n"
                + "  --force          overwrite the same-version install / reset template drift / replace a legacy IDE entry\n\n"
                + "Exit codes: 0 ok; 1 usage error; 2 input or conflict; 3 execution failed; 4 environment not ready\n";
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        List<String> positionals = options.positionals();
        if (positionals.isEmpty()) {
            throw new IllegalArgumentException("specify one of: setup, install, use, init, browser, doctor, print");
        }
        String operation = positionals.get(0).trim().toLowerCase(Locale.ROOT);
        requireOptions(options, operation);
        requirePositionals(operation, positionals);

        Path root = options.has("repo")
                ? ProjectRoot.resolve(ProjectRoot.locate(), options.require("repo", "repo root"))
                : ProjectRoot.locate();
        String version = positionals.size() > 1 ? positionals.get(1) : options.get("version");
        Path from = options.has("from")
                ? ProjectRoot.resolve(root, options.require("from", "MCP distribution zip"))
                : null;
        Path config = options.has("config")
                ? ProjectRoot.resolve(root, options.require("config", "MCP config file"))
                : null;

        McpDoctor.TimeoutSource timeoutSource = options.has("timeout")
                ? McpDoctor.TimeoutSource.CLI_OPTION
                : McpDoctor.TimeoutSource.DEFAULT;
        McpRequest request = new McpRequest(operation, root, version, from,
                options.get("expected-sha256"), options.get("checksum"), options.flag("force"),
                options.flag("set-current"), options.flag("local-only"), options.flag("portable"),
                options.getOr("ide", "vscode"), config, options.get("origin"),
                options.intValue("timeout", McpDoctor.DEFAULT_TIMEOUT_MS, 1_000, 120_000),
                timeoutSource,
                McpPrintOperation.normalizeFormat(options.get("format")));
        return McpOperations.run(request, out, err);
    }

    private static void requireOptions(CliOptions options, String operation) {
        switch (operation) {
            case "install" -> options.requireOnly(
                    "repo", "from", "expected-sha256", "force", "set-current", "help");
            case "use" -> options.requireOnly("repo", "local-only", "help");
            case "init" -> options.requireOnly(
                    "repo", "ide", "version", "checksum", "force", "portable", "help");
            case "setup" -> options.requireOnly(
                    "repo", "from", "expected-sha256", "ide", "force", "portable", "timeout", "help");
            case "browser" -> options.requireOnly(
                    "repo", "origin", "ide", "force", "portable", "help");
            case "doctor" -> options.requireOnly("repo", "config", "timeout", "help");
            case "print" -> options.requireOnly("repo", "format", "help");
            default -> throw new IllegalArgumentException("unsupported mcp operation: " + operation);
        }
    }

    private static void requirePositionals(String operation, java.util.List<String> positionals) {
        int size = positionals.size();
        if ("setup".equals(operation)) {
            if (size < 1 || size > 2) {
                throw new IllegalArgumentException("setup accepts at most 1 positional argument (<version>)");
            }
            return;
        }
        if ("browser".equals(operation)) {
            if (size != 2 || !"on".equalsIgnoreCase(positionals.get(1))) {
                throw new IllegalArgumentException("browser supports only: pw mcp browser on --origin <https://host[:port]>");
            }
            return;
        }
        int expected = "install".equals(operation) || "use".equals(operation) ? 2 : 1;
        if (size != expected) {
            throw new IllegalArgumentException(operation + " expects " + (expected - 1) + " positional argument(s)");
        }
    }
}
