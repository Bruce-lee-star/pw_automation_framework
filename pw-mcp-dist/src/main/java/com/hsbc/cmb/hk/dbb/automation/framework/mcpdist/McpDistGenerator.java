package com.hsbc.cmb.hk.dbb.automation.framework.mcpdist;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * 生成 MCP 分发包的 {@code manifest.json} 与内部 {@code SHA256SUMS}。
 *
 * <p>只在构建期运行；版本、主类与 launcher 全部由 Maven 传入，避免第二份手写清单。
 * 校验值覆盖包内每个文件（含 manifest），不覆盖 ZIP 自身——ZIP 级校验值由归档外的
 * {@code .zip.sha256} 提供。</p>
 */
public final class McpDistGenerator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpDistGenerator() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException(
                    "usage: McpDistGenerator <stagingDir> <version> <launcherMain> <bridgeMain>");
        }
        Path staging = Path.of(args[0]).toAbsolutePath().normalize();
        String version = args[1].trim();
        String launcherMain = args[2].trim();
        String bridgeMain = args[3].trim();
        if (version.isEmpty() || launcherMain.isEmpty() || bridgeMain.isEmpty()) {
            throw new IllegalArgumentException("version / launcherMain / bridgeMain must not be blank");
        }
        if (!Files.isDirectory(staging)) {
            throw new IllegalArgumentException("staging directory does not exist: " + staging);
        }

        String manifest = manifest(version, launcherMain, bridgeMain, staging);
        Files.writeString(staging.resolve("manifest.json"), manifest, StandardCharsets.UTF_8);

        StringBuilder sums = new StringBuilder();
        List<Path> files = stagedFiles(staging);
        for (Path file : files) {
            sums.append(sha256(Files.readAllBytes(file)))
                    .append("  ")
                    .append(relative(staging, file))
                    .append('\n');
        }
        Files.writeString(staging.resolve("SHA256SUMS"), sums.toString(), StandardCharsets.UTF_8);
    }

    private static String manifest(String version, String launcherMain, String bridgeMain,
                                   Path staging) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("version", version);
        root.put("configSchemaVersion", 1);
        root.put("transport", "stdio");
        root.put("java", ">=17");
        root.put("mainClass", launcherMain);
        root.put("bridgeMainClass", bridgeMain);

        ObjectNode launchers = root.putObject("launchers");
        launchers.put("posix", "bin/pw-mcp");
        launchers.put("windows", "bin/pw-mcp.cmd");

        ArrayNode classpath = root.putArray("classpath");
        try (Stream<Path> jars = Files.list(staging.resolve("lib"))) {
            jars.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .map(path -> "lib/" + path.getFileName())
                    .forEach(classpath::add);
        }
        if (classpath.isEmpty()) {
            throw new IOException("no runtime jars in " + staging.resolve("lib"));
        }
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
    }

    private static List<Path> stagedFiles(Path staging) throws IOException {
        try (Stream<Path> walk = Files.walk(staging)) {
            return walk.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().equals("SHA256SUMS"))
                    .sorted(Comparator.comparing(path -> relative(staging, path)))
                    .toList();
        }
    }

    private static String relative(Path staging, Path file) {
        return staging.relativize(file).toString().replace('\\', '/');
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK must provide SHA-256", e);
        }
    }
}
