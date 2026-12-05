package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 定位"框架根目录"（包含 {@code pw-cli/pom.xml} 的那一层）与用户级运行时目录。
 *
 * <p>工程内的产物（{@code tmp/pw-run}、{@code mcp-server.cmd}）挂在根目录下；运行时依赖装在
 * 用户目录 {@code ~/.pw/lib}，与具体工程解耦：{@code mvn clean} 不会把它删掉，多个工程共用同一份。
 * 用 {@code -Dpw.root=...} 覆盖根目录、{@code -Dpw.home=...} / {@code PW_HOME} 覆盖用户目录
 * （CI 与测试用）。找不到根目录时退化为当前工作目录——不猜上级，避免误写仓库外的位置。</p>
 */
final class ProjectRoot {

    private static final String OVERRIDE_PROPERTY = "pw.root";
    /** 用户级目录：默认 {@code ~/.pw}，可用 {@code PW_HOME} 或 {@code -Dpw.home} 覆盖。 */
    private static final String HOME_PROPERTY = "pw.home";
    private static final String HOME_ENV = "PW_HOME";
    private static final String DEFAULT_HOME = ".pw";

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

    /** 用户级目录（默认 {@code ~/.pw}）：运行时依赖装在这里，不属于任何工程，也不在 {@code target/} 下。 */
    static Path homeDir() {
        String property = System.getProperty(HOME_PROPERTY);
        String configured = property == null || property.isBlank() ? System.getenv(HOME_ENV) : property;
        Path home = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), DEFAULT_HOME)
                : Path.of(configured.trim());
        return home.toAbsolutePath().normalize();
    }

    /** {@code ~/.pw/lib}：启动器、IDE 桥脚本与 doctor 共同认可的运行时 classpath（install 负责安装）。 */
    static Path libDir() {
        return homeDir().resolve("lib");
    }

    /** {@code tmp/pw-run}：每次编排的产物根目录（runId 子目录由 {@link RunContext} 分配）。 */
    static Path runRoot(Path root) {
        return root.resolve("tmp").resolve("pw-run");
    }

    /** 把用户给的相对路径按根目录展开：命令行里的 {@code logs/x.jsonl} 必须与从哪一层启动无关。 */
    static Path resolve(Path root, String raw) {
        Path path = Path.of(raw.trim());
        return (path.isAbsolute() ? path : root.resolve(path)).normalize().toAbsolutePath();
    }
}
