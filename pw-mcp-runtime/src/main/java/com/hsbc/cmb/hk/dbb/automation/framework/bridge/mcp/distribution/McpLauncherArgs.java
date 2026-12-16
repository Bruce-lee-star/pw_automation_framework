package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.StringJoiner;

/**
 * 安装期生成的 Java 参数文件。
 *
 * <p>Windows cmd 的命令行长度上限无法容纳完整 classpath；shim 改为 {@code java @launcher.args}。
 * 绝对路径在安装时确定，参数文件不进分发 zip，doctor 负责与 classpath 清单复核。</p>
 */
public final class McpLauncherArgs {

    /** 版本目录下的参数文件名。 */
    public static final String FILE_NAME = "launcher.args";

    private McpLauncherArgs() {
    }

    /** 从已校验的 classpath 清单生成参数文件。 */
    public static void write(Path versionDir) throws IOException {
        McpFiles.atomicWrite(versionDir.resolve(FILE_NAME), render(versionDir));
    }

    /**
     * 复核参数文件仍与当前版本清单和主类一致。
     *
     * <p>用"重建一份再整体比较"而不是逐段 {@code contains}：后者会让"清单里的条目都在、但另外
     * 多加了一个 jar"这种情况通过——多进来的那个 jar 直接进了 JVM classpath。</p>
     */
    public static void validate(Path versionDir) throws IOException {
        Path file = versionDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw McpDistributionException.input("missing launcher args file: " + file);
        }
        String actual = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String expected = render(versionDir);
        if (!expected.equals(actual)) {
            throw McpDistributionException.input("launcher args does not match manifest/classpath: " + file
                    + " (run install again to regenerate it)");
        }
    }

    /** 参数文件正文：只有读清单这一处来源，写入与复核共用同一段拼装。 */
    private static String render(Path versionDir) throws IOException {
        McpArtifactManifest manifest = McpArtifactManifest.parse(versionDir.resolve("manifest.json"));
        List<String> entries = McpClasspath.read(versionDir);
        Path absolute = versionDir.toAbsolutePath().normalize();
        StringJoiner classpath = new StringJoiner(
                String.valueOf(File.separatorChar == '\\' ? ';' : ':'));
        for (String entry : entries) {
            classpath.add(absolute.resolve(entry.replace('/', File.separatorChar))
                    .toString().replace('\\', '/'));
        }
        return "-cp\n\"" + classpath + "\"\n" + manifest.mainClass() + "\n";
    }
}
