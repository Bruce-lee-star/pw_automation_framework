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

    /**
     * 计算文件 SHA-256（小写十六进制）。
     *
     * <p>按 64 KiB 流过一遍，不把文件读进内存：{@code serve} 启动时要哈希整条 classpath，
     * {@code readAllBytes} 在几十兆的 jar 上会白占一份堆，且对超大文件直接 OOM。</p>
     */
    public static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK must provide SHA-256", e);
        }
        byte[] buffer = new byte[64 * 1024];
        try (java.io.InputStream in = Files.newInputStream(file);
             java.security.DigestInputStream stream = new java.security.DigestInputStream(in, digest)) {
            while (stream.read(buffer) != -1) {
                //  摘要由 DigestInputStream 在 read 时更新，这里只需要把流读完。
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** 解析 {@code sha256:<hex>}；不接受空值或截断值。 */
    public static String parse(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.startsWith("sha256:")) {
            throw McpDistributionException.input("checksum must look like sha256:<64 hex chars>");
        }
        String hexValue = value.substring("sha256:".length());
        if (!HEX.matcher(hexValue).matches()) {
            throw McpDistributionException.input("checksum is not a valid SHA-256: " + raw);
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
            throw McpDistributionException.input("archive SHA-256 mismatch: expected=" + expectedHex
                    + ", actual=" + actual + ", file=" + archive);
        }
    }

    /** 校验安装目录内的 SHA256SUMS；返回已校验文件数。 */
    public static int verifyTree(Path root, Path sumsFile) throws IOException {
        if (!Files.isRegularFile(sumsFile)) {
            throw McpDistributionException.input("missing SHA256SUMS: " + sumsFile);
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
                throw McpDistributionException.input("malformed SHA256SUMS line: " + line);
            }
            String expected = parse("sha256:" + parts[0]);
            Path target = safeResolve(root, parts[1]);
            if (!Files.isRegularFile(target)) {
                throw McpDistributionException.input("SHA256SUMS references a missing file: " + parts[1]);
            }
            String actual = sha256(target);
            if (!expected.equals(actual)) {
                throw McpDistributionException.input("file checksum failed: " + parts[1]);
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
                throw McpDistributionException.input("SHA256SUMS does not cover file: " + relative);
            }
        }
        if (checked == 0) {
            throw McpDistributionException.input("SHA256SUMS has no entries: " + sumsFile);
        }
        return checked;
    }

    private static Path safeResolve(Path root, String raw) {
        Path relative = Path.of(raw.replace('/', java.io.File.separatorChar)).normalize();
        if (relative.getRoot() != null || relative.startsWith("..")) {
            throw McpDistributionException.input("illegal path in SHA256SUMS: " + raw);
        }
        return root.resolve(relative).normalize();
    }
}
