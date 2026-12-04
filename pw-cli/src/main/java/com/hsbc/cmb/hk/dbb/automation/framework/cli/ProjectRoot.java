package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 定位"框架根目录"（包含 {@code pw-cli/pom.xml} 的那一层）。
 *
 * <p>编排层要读写 {@code pw-cli/target/lib}、{@code target/pw-run}、{@code mcp-server.cmd}，
 * 全部相对根目录；用 {@code -Dpw.root=...} 可显式覆盖（CI 与测试用）。找不到根目录时退化为
 * 当前工作目录——不猜上级，避免误写仓库外的位置。</p>
 */
final class ProjectRoot {

    private static final String OVERRIDE_PROPERTY = "pw.root";

    private ProjectRoot() {
    }

    static Path locate() {
        String override = System.getProperty(OVERRIDE_PROPERTY);
        if (override != null && !override.isBlank()) {
            Path path = Path.of(override.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) {
                throw new IllegalArgumentException("-D" + OVERRIDE_PROPERTY + " 不是目录：" + path);
            }
            return path;
        }
        Path start = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path candidate = start; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("pw-cli").resolve("pom.xml"))) {
                return candidate;
            }
        }
        return start;
    }

    /** {@code pw-cli/target/lib}：启动器与 doctor 共同认可的依赖目录。 */
    static Path libDir(Path root) {
        return root.resolve("pw-cli").resolve("target").resolve("lib");
    }

    /** {@code target/pw-run}：每次运行的产物根目录（run 台账在其下按 runId 分目录）。 */
    static Path runRoot(Path root) {
        return root.resolve("target").resolve("pw-run");
    }

    /** 把用户给的相对路径按根目录展开：命令行里的 {@code logs/x.jsonl} 必须与从哪一层启动无关。 */
    static Path resolve(Path root, String raw) {
        Path path = Path.of(raw.trim());
        return (path.isAbsolute() ? path : root.resolve(path)).normalize().toAbsolutePath();
    }
}
