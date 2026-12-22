package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpFiles;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.SkillCatalog;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * {@code pw skill}：查看与安装随包分发的 MCP 能力 Skill。
 *
 * <h2>为什么需要一个命令，而不是只放文件</h2>
 * <p>Skill 的正文活在 jar 的 classpath 里：人能读，Agent 不一定找得到；客户端能读，但各自的技能目录又不
 * 一样。所以给它两个出口——{@code show} 把正文原样打到 stdout（脚本、Agent、CI 都能取），
 * {@code install} 落到指定的技能目录（客户端能自动发现）。两者内容同源，不会出现"文档一份、包里一份"。
 *
 * <h2>不覆盖原则</h2>
 * <p>目标已存在且内容不同 → 默认拒绝，要覆盖必须显式 {@code --force}。技能文件可能被本仓改过，
 * 静默覆盖等于把本地调整吞掉。
 */
final class SkillCommand implements PwCommand {

    /** 默认落到 {@code .github/skills}：Copilot 系客户端的约定位置。 */
    private static final String DEFAULT_TARGET = ".github/skills";

    @Override
    public String name() {
        return "skill";
    }

    @Override
    public String summary() {
        return "List, show or install the shipped MCP capability skills";
    }

    @Override
    public String usage() {
        return """
                Usage: pw skill <list|show|install> [options]

                list
                  pw skill list [--json]
                  The shipped skills, one line each: name, description and where it lands.

                show
                  pw skill show <name>
                  Print the skill body verbatim (frontmatter included). stdout carries the markdown only,
                  so it can be redirected or fed to another tool.

                install
                  pw skill install [--repo <dir>] [--dir <path>] [--force]
                  Copy every shipped skill to <repo>\\.github\\skills\\<name>\\SKILL.md (or to --dir).
                  Existing files with different content are left alone unless --force is given.

                Common:
                  --repo <dir>  repo root; defaults to the current project root

                Exit codes: 0 ok; 1 usage error; 2 input or conflict
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        List<String> positionals = options.positionals();
        if (positionals.isEmpty()) {
            throw new IllegalArgumentException("specify one of: list, show, install");
        }
        String operation = positionals.get(0).trim().toLowerCase(Locale.ROOT);
        return switch (operation) {
            case "list" -> list(options, out, err);
            case "show" -> show(options, positionals, out, err);
            case "install" -> install(options, out, err);
            default -> throw new IllegalArgumentException("unsupported skill operation: " + operation);
        };
    }

    private int list(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("json", "help");
        List<SkillCatalog.Skill> skills = loadAll(err);
        if (skills == null) {
            return PwCli.EXIT_INPUT;
        }
        if (options.flag("json")) {
            StringBuilder json = new StringBuilder("[\n");
            for (int index = 0; index < skills.size(); index++) {
                SkillCatalog.Skill skill = skills.get(index);
                json.append("  {\"name\":\"").append(skill.name())
                        .append("\",\"description\":\"").append(escape(skill.description()))
                        .append("\",\"chars\":").append(skill.body().length()).append('}');
                json.append(index + 1 < skills.size() ? ",\n" : "\n");
            }
            out.println(json.append(']'));
            return PwCli.EXIT_OK;
        }
        out.println("shipped skills (" + skills.size() + "), read with 'pw skill show <name>':");
        for (SkillCatalog.Skill skill : skills) {
            out.println("  " + skill.name());
            out.println("      " + skill.description());
        }
        out.println("install into a client directory: pw skill install [--dir <path>]");
        return PwCli.EXIT_OK;
    }

    private int show(CliOptions options, List<String> positionals, PrintStream out, PrintStream err) {
        options.requireOnly("help");
        if (positionals.size() != 2) {
            err.println("pw skill show expects exactly one skill name; known: " + SkillCatalog.NAMES);
            return PwCli.EXIT_USAGE;
        }
        String name = positionals.get(1).trim();
        if (!SkillCatalog.NAMES.contains(name)) {
            err.println("unknown skill: " + name + "; known: " + SkillCatalog.NAMES);
            return PwCli.EXIT_USAGE;
        }
        try {
            String body = SkillCatalog.load(name).body();
            out.print(body);
            if (!body.endsWith("\n")) {
                out.println();
            }
            return PwCli.EXIT_OK;
        } catch (IOException e) {
            err.println("cannot read the skill: " + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
    }

    private int install(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("repo", "dir", "force", "help");
        boolean force = options.flag("force");
        Path target = resolveTarget(options, err);
        if (target == null) {
            return PwCli.EXIT_INPUT;
        }
        List<SkillCatalog.Skill> skills = loadAll(err);
        if (skills == null) {
            return PwCli.EXIT_INPUT;
        }
        try {
            McpFiles.requireNoSymlink(target);
        } catch (IOException e) {
            err.println("refusing a symlinked skill directory: " + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
        int written = 0;
        int unchanged = 0;
        for (SkillCatalog.Skill skill : skills) {
            Path skillDir = target.resolve(skill.name());
            Path file = skillDir.resolve(SkillCatalog.FILE_NAME);
            byte[] desired = skill.body().getBytes(StandardCharsets.UTF_8);
            try {
                //  --force 也不穿越链接：先拒绝，再决定读、覆盖还是跳过。
                McpFiles.requireNoSymlink(skillDir);
                McpFiles.requireNoSymlink(file);
                if (McpFiles.safeIsRegularFile(file)
                        && java.util.Arrays.equals(Files.readAllBytes(file), desired)) {
                    unchanged++;
                    continue;
                }
                if (McpFiles.safeIsRegularFile(file) && !force) {
                    err.println("a different file already exists: " + file + " (pass --force to replace it)");
                    return PwCli.EXIT_INPUT;
                }
                Files.createDirectories(skillDir);
                McpFiles.atomicWrite(file, skill.body());
                written++;
            } catch (IOException e) {
                err.println("cannot write " + file + ": " + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }
        out.println("skills: written=" + written + ", unchanged=" + unchanged + ", dir=" + target);
        out.println("next: point the client's skill directory here, or read one with 'pw skill show <name>'");
        return PwCli.EXIT_OK;
    }

    private static Path resolveTarget(CliOptions options, PrintStream err) {
        if (options.has("dir")) {
            Path dir = ProjectRoot.resolve(ProjectRoot.locate(), options.require("dir", "target directory"));
            return dir.toAbsolutePath().normalize();
        }
        Path root = options.has("repo")
                ? ProjectRoot.resolve(ProjectRoot.locate(), options.require("repo", "repo root"))
                : ProjectRoot.locate();
        if (!Files.isDirectory(root)) {
            err.println("repo root is not a directory: " + root);
            return null;
        }
        return root.resolve(DEFAULT_TARGET).toAbsolutePath().normalize();
    }

    private static List<SkillCatalog.Skill> loadAll(PrintStream err) {
        try {
            return SkillCatalog.all();
        } catch (IOException e) {
            err.println("cannot read the shipped skills: " + e.getMessage());
            return null;
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}