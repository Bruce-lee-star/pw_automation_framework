package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;

/** 本机审批签名密钥的复用/生成；密钥只在用户目录，不进业务仓库。 */
public final class McpApprovalKeys {

    private static final Logger LOG = LoggerFactory.getLogger(McpApprovalKeys.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MIN_KEY_CHARS = 32;
    private static final int KEY_CHARS = MIN_KEY_CHARS * 2;
    private static final int MIN_DISTINCT_HEX_DIGITS = 8;

    private McpApprovalKeys() {
    }

    /**
     * 复用已有有效密钥，否则生成新密钥。
     *
     * @return {@code created} / {@code reused}，仅用于输出说明，不打印密钥内容
     */
    public static String ensure(Path keyFile) throws IOException {
        if (Files.isRegularFile(keyFile)) {
            String existing = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
            if (isUsable(existing)) {
                tightenPermissions(keyFile);
                return "reused";
            }
            LOG.warn("Existing approval key at {} is not a strong {}-char hex value; regenerating",
                    keyFile, KEY_CHARS);
        }
        writeNewKey(keyFile);
        return "created";
    }

    /** 桥配置与 doctor 共用的密钥强度判定：长度、十六进制格式与最低离散度缺一不可。 */
    public static boolean isUsable(String key) {
        if (key == null) {
            return false;
        }
        String trimmed = key.trim();
        if (trimmed.length() != KEY_CHARS) {
            return false;
        }
        int distinct = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            int digit = Character.digit(trimmed.charAt(i), 16);
            if (digit < 0) {
                return false;
            }
            distinct |= 1 << digit;
        }
        return Integer.bitCount(distinct) >= MIN_DISTINCT_HEX_DIGITS;
    }

    /** POSIX 平台上收紧失败必须中断，不能让密钥以宽松权限继续可用。 */
    public static void tightenPermissions(Path keyFile) throws IOException {
        try {
            Files.setPosixFilePermissions(keyFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            LOG.debug("POSIX permissions unavailable for {}; relying on filesystem ACL", keyFile);
        } catch (IOException e) {
            throw new IOException("cannot tighten approval key permissions for " + keyFile, e);
        }
    }

    private static void writeNewKey(Path keyFile) throws IOException {
        Path absolute = keyFile.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent == null) {
            throw new IOException("approval key path has no parent directory: " + keyFile);
        }
        Files.createDirectories(parent);
        byte[] raw = new byte[MIN_KEY_CHARS];
        RANDOM.nextBytes(raw);
        Path temp = Files.createTempFile(parent, "approval-key-", ".tmp");
        try {
            tightenPermissions(temp);
            Files.writeString(temp, HexFormat.of().formatHex(raw) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
