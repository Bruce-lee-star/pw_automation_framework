package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 分发包 runtime classpath 清单。
 *
 * <p>清单在构建期由 manifest.classpath 派生并纳入 SHA256SUMS；运行时 shim 只读清单，
 * 不再用 {@code lib/*} 通配符吞入未列 jar。doctor 负责复核清单与 manifest 一致。</p>
 */
public final class McpClasspath {

    /** 版本目录下的清单文件名。 */
    public static final String FILE_NAME = "classpath.txt";

    private McpClasspath() {
    }

    /** 构建期写入清单；调用方负责把它纳入 SHA256SUMS。 */
    public static void write(Path versionDir, List<String> classpath) throws IOException {
        if (classpath == null || classpath.isEmpty()) {
            throw McpDistributionException.input("classpath manifest must not be empty");
        }
        StringBuilder content = new StringBuilder();
        for (String entry : classpath) {
            requireSafe(entry);
            content.append(entry).append('\n');
        }
        McpFiles.atomicWrite(versionDir.resolve(FILE_NAME), content.toString());
    }

    /** 读取清单；空行与 # 注释无害。 */
    public static List<String> read(Path versionDir) throws IOException {
        Path file = versionDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw McpDistributionException.input("missing classpath manifest: " + file);
        }
        List<String> entries = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String entry = line.trim();
            if (entry.isEmpty() || entry.startsWith("#")) {
                continue;
            }
            requireSafe(entry);
            entries.add(entry);
        }
        if (entries.isEmpty()) {
            throw McpDistributionException.input("classpath manifest has no entries: " + file);
        }
        return List.copyOf(entries);
    }

    /** 校验清单与 manifest 一致，且每个 jar 都真实存在。 */
    public static void validate(Path versionDir, McpArtifactManifest manifest) throws IOException {
        List<String> entries = read(versionDir);
        if (!entries.equals(manifest.classpath())) {
            throw McpDistributionException.input("classpath manifest does not match manifest.classpath: "
                    + versionDir.resolve(FILE_NAME));
        }
        for (String entry : entries) {
            Path jar = versionDir.resolve(entry.replace('/', java.io.File.separatorChar));
            if (!Files.isRegularFile(jar)) {
                throw McpDistributionException.input("distribution is missing a classpath jar: " + entry);
            }
        }
        manifest.verifyArtifacts(versionDir);
    }

    private static void requireSafe(String entry) {
        String normalized = entry.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("..")
                || !normalized.startsWith("lib/") || !normalized.endsWith(".jar")) {
            throw McpDistributionException.input("invalid classpath entry: " + entry);
        }
    }
}
