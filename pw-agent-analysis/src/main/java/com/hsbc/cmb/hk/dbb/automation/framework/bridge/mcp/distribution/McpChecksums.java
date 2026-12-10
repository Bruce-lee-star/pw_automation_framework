package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** SHA-256 校验：同时覆盖 ZIP 级校验值与包内逐文件校验。 */
public final class McpChecksums {

    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private McpChecksums() {
    }

    /** 计算文件 SHA-256（小写十六进制）。 */
    public static String sha256(Path file) throws IOException {
        return hex(Files.readAllBytes(file));
    }

    /** 解析 {@code sha256:<hex>}；不接受空值或截断值。 */
    public static String parse(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.startsWith("sha256:")) {
            throw McpDistributionException.input("checksum 必须形如 sha256:<64位十六进制>");
        }
        String hexValue = value.substring("sha256:".length());
        if (!HEX.matcher(hexValue).matches()) {
            throw McpDistributionException.input("checksum 不是合法 SHA-256：" + raw);
        }
        return hexValue.toLowerCase(java.util.Locale.ROOT);
    }

    /** 比较两个可能带或不带 {@code sha256:} 前缀的校验值。 */
    public static boolean same(String left, String right) {
        return parse(left).equals(parse(right));
    }

    /** 校验归档文件；expected 可直接传 {@code sha256:...}。 */
    public static void verifyArchive(Path archive, String expected) throws IOException {
        String expectedHex = parse(expected);
        String actual = sha256(archive);
        if (!expectedHex.equals(actual)) {
            throw McpDistributionException.input("归档 SHA-256 不匹配：expected=" + expectedHex
                    + ", actual=" + actual + ", file=" + archive);
        }
    }

    /** 校验安装目录内的 SHA256SUMS；返回已校验文件数。 */
    public static int verifyTree(Path root, Path sumsFile) throws IOException {
        if (!Files.isRegularFile(sumsFile)) {
            throw McpDistributionException.input("缺少 SHA256SUMS：" + sumsFile);
        }
        int checked = 0;
        Set<String> listed = new HashSet<>();
        for (String line : Files.readAllLines(sumsFile, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\s+", 2);
            if (parts.length != 2) {
                throw McpDistributionException.input("SHA256SUMS 行格式错误：" + line);
            }
            String expected = parse("sha256:" + parts[0]);
            Path target = safeResolve(root, parts[1]);
            if (!Files.isRegularFile(target)) {
                throw McpDistributionException.input("SHA256SUMS 指向的文件不存在：" + parts[1]);
            }
            String actual = sha256(target);
            if (!expected.equals(actual)) {
                throw McpDistributionException.input("文件校验失败：" + parts[1]);
            }
            listed.add(parts[1].replace('\\', '/'));
            checked++;
        }
        String sumsRelative = root.toAbsolutePath().normalize()
                .relativize(sumsFile.toAbsolutePath().normalize())
                .toString().replace('\\', '/');
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (listed.contains(relative) || relative.equals(sumsRelative)) {
                    continue;
                }
                throw McpDistributionException.input("SHA256SUMS 未覆盖文件：" + relative);
            }
        }
        if (checked == 0) {
            throw McpDistributionException.input("SHA256SUMS 没有任何校验条目：" + sumsFile);
        }
        return checked;
    }

    private static Path safeResolve(Path root, String raw) {
        Path relative = Path.of(raw.replace('/', java.io.File.separatorChar)).normalize();
        if (relative.isAbsolute() || relative.startsWith("..")) {
            throw McpDistributionException.input("SHA256SUMS 路径非法：" + raw);
        }
        return root.resolve(relative).normalize();
    }

    private static String hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK must provide SHA-256", e);
        }
    }
}
