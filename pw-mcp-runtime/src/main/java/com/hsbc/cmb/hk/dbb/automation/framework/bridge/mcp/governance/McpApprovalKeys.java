package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;

/** 本机审批签名密钥的复用/生成；密钥只在用户目录，不进业务仓库。 */
public final class McpApprovalKeys {

    private static final Logger LOG = LoggerFactory.getLogger(McpApprovalKeys.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MIN_KEY_CHARS = 32;
    private static final int KEY_CHARS = MIN_KEY_CHARS * 2;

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
            LOG.warn("Existing approval key at {} is not a {}-char hex value; regenerating", keyFile, KEY_CHARS);
        }
        Path parent = keyFile.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] raw = new byte[MIN_KEY_CHARS];
        RANDOM.nextBytes(raw);
        Files.writeString(keyFile, HexFormat.of().formatHex(raw) + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        tightenPermissions(keyFile);
        return "created";
    }

    private static boolean isUsable(String key) {
        if (key.length() != KEY_CHARS) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static void tightenPermissions(Path keyFile) {
        try {
            Files.setPosixFilePermissions(keyFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            LOG.debug("POSIX permissions unavailable for {}; relying on filesystem ACL", keyFile);
        } catch (IOException e) {
            LOG.warn("Cannot tighten permissions for {}: {}", keyFile, e.getMessage());
        }
    }
}
