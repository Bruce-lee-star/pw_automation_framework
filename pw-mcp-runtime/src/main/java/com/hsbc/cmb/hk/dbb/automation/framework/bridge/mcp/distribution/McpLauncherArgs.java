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
        McpArtifactManifest manifest = McpArtifactManifest.parse(versionDir.resolve("manifest.json"));
        List<String> entries = McpClasspath.read(versionDir);
        Path absolute = versionDir.toAbsolutePath().normalize();
        StringJoiner classpath = new StringJoiner(
                String.valueOf(File.separatorChar == '\\' ? ';' : ':'));
        for (String entry : entries) {
            classpath.add(absolute.resolve(entry.replace('/', File.separatorChar))
                    .toString().replace('\\', '/'));
        }
        String content = "-cp\n\"" + classpath + "\"\n" + manifest.mainClass() + "\n";
        McpFiles.atomicWrite(versionDir.resolve(FILE_NAME), content);
    }

    /** 复核参数文件仍与当前版本清单和主类一致。 */
    public static void validate(Path versionDir) throws IOException {
        Path file = versionDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw McpDistributionException.input("missing launcher args file: " + file);
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        McpArtifactManifest manifest = McpArtifactManifest.parse(versionDir.resolve("manifest.json"));
        if (!content.contains(manifest.mainClass())) {
            throw McpDistributionException.input("launcher args main class does not match manifest: " + file);
        }
        Path absolute = versionDir.toAbsolutePath().normalize();
        for (String entry : McpClasspath.read(versionDir)) {
            String expected = absolute.resolve(entry.replace('/', File.separatorChar))
                    .toString().replace('\\', '/');
            if (!content.contains(expected)) {
                throw McpDistributionException.input("launcher args classpath does not match manifest: " + file);
            }
        }
    }
}
