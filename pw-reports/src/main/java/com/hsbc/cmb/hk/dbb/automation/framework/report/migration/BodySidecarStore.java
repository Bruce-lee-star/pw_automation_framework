package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 正文旁路存储（sidecar）：<b>完整正文不截断</b>落盘，记录里只留 {@code sha256 / bytes / preview / sidecar}。
 *
 * <p>为什么不用内联：既有 {@code AbstractRestJob.previewBody} 走 512 字符截断，长响应的差异会被
 * 直接切掉，比对结果就成了假 PASS。sidecar 让"比较"与"报告体积"彻底解耦（不变量 I6）。</p>
 *
 * <p>崩溃语义：先写 sidecar、后写记录，保证不会出现"记录指向不存在的正文"；反向残留（孤儿文件）
 * 由比对器忽略并计数。</p>
 */
public final class BodySidecarStore {

    /** 正文目录名（相对 role 目录）。 */
    public static final String BODIES_DIR = "bodies";

    private final Path root;
    private final int previewBytes;

    public BodySidecarStore(Path roleDir, int previewBytes) {
        this.root = roleDir.resolve(BODIES_DIR);
        this.previewBytes = previewBytes <= 0 ? 256 : previewBytes;
    }

    /**
     * 落一份正文。
     *
     * @param suffix  {@code req} / {@code resp}
     * @param content 已脱敏的正文原文；{@code null}/空串返回 {@link BodyRef#empty()}
     * @return 正文引用（含相对路径）
     */
    public BodyRef write(String suffix, String content) {
        if (content == null || content.isEmpty()) {
            return BodyRef.empty();
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256(bytes);
        String fileName = sha256.substring(0, 16) + "." + suffix;
        try {
            Files.createDirectories(root);
            Path target = root.resolve(fileName);
            if (!Files.exists(target)) {
                Files.write(target, bytes);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("failed to write migration body sidecar: " + fileName, ex);
        }
        return new BodyRef(sha256, bytes.length, truncateUtf8(content, previewBytes),
                BODIES_DIR + "/" + fileName);
    }

    /** 按记录里的相对路径读回完整正文；越界或文件缺失返回 {@code null}。 */
    public String read(Path roleDir, String relativePath) {
        if (relativePath == null || relativePath.isBlank() || roleDir == null) {
            return null;
        }
        Path relative;
        try {
            relative = Path.of(relativePath).normalize();
        } catch (java.nio.file.InvalidPathException ex) {
            return null;
        }
        if (relative.isAbsolute() || relative.startsWith("..")
                || relative.getNameCount() < 2 || !BODIES_DIR.equals(relative.getName(0).toString())) {
            return null;
        }
        Path base = roleDir.toAbsolutePath().normalize();
        Path bodiesRoot = base.resolve(BODIES_DIR);
        Path target = base.resolve(relative);
        if (!target.startsWith(bodiesRoot)) {
            return null;
        }
        if (!Files.isRegularFile(target)) {
            return null;
        }
        try {
            return Files.readString(target, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("failed to read migration body sidecar: " + target, ex);
        }
    }

    /** 正文 sha256（小写十六进制，不带前缀）。 */
    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }

    /**
     * UTF-8 边界安全截断：不把多字节字符切成乱码。
     *
     * <p>预览只用于展示，不参与比较；因此这里允许"少一个字符"也不能出现半个汉字。</p>
     */
    public static String truncateUtf8(String text, int maxBytes) {
        if (text == null) {
            return null;
        }
        if (maxBytes <= 0) {
            return "";
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    /** 正文引用（不可变）。 */
    public static final class BodyRef {
        private static final BodyRef EMPTY = new BodyRef(null, 0, null, null);

        private final String sha256;
        private final long bytes;
        private final String preview;
        private final String sidecar;

        BodyRef(String sha256, long bytes, String preview, String sidecar) {
            this.sha256 = sha256;
            this.bytes = bytes;
            this.preview = preview;
            this.sidecar = sidecar;
        }

        public static BodyRef empty() {
            return EMPTY;
        }

        public String getSha256() {
            return sha256;
        }

        public long getBytes() {
            return bytes;
        }

        public String getPreview() {
            return preview;
        }

        public String getSidecar() {
            return sidecar;
        }

        public boolean isEmpty() {
            return sha256 == null;
        }
    }
}