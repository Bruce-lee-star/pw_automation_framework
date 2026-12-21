package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * 框架自有的 TLS 客户端证书规格（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p>Playwright 1.65 事实：客户端证书只能在 {@code Browser.NewContextOptions.setClientCertificates}
 * 建 Context 时设置；每一项必须 {@code cert+key} 或 {@code pfx} 二选一，且同项「路径」与「内联字节」
 * 不能同时给出（驱动序列化时路径优先，字节会被静默忽略）。本类在构造期完成这些校验，非法 spec
 * 在进入驱动前 fail-fast。</p>
 *
 * <p>口令以 {@link SecretValue} 承载：{@code ENC(...)} 语义由包装类委托 pw-core 解密工具处理，
 * {@link #toString()} 只输出 origin / 模式 / 掩码，绝不回显口令或证书字节内容。</p>
 */
public final class ClientCertificateSpec {

    private final String origin;
    private final Path certPath;
    private final Path keyPath;
    private final Path pfxPath;
    private final byte[] cert;
    private final byte[] key;
    private final byte[] pfx;
    private final SecretValue passphrase;

    /** 路径式构造器（配置门面与业务最常用的形态）：PEM 路径对或单个 PFX 路径。 */
    public ClientCertificateSpec(String origin, Path certPath, Path keyPath, Path pfxPath,
                                 SecretValue passphrase) {
        this(origin, certPath, keyPath, pfxPath, null, null, null, passphrase);
    }

    /**
     * 完整构造器：允许内联字节，但同一项的路径与字节互斥（由构造期校验保证）。
     *
     * @param origin     证书适用的精确 origin（https 协议 + 主机名 + 可选端口）
     * @param certPath   PEM 证书路径（与 {@code cert} 二选一）
     * @param keyPath    PEM 私钥路径（与 {@code key} 二选一）
     * @param pfxPath    PFX/PKCS12 路径（与 {@code pfx} 二选一）
     * @param cert       PEM 证书内联字节（与 {@code certPath} 二选一）
     * @param key        PEM 私钥内联字节（与 {@code keyPath} 二选一）
     * @param pfx        PFX/PKCS12 内联字节（与 {@code pfxPath} 二选一）
     * @param passphrase 私钥口令（可空；以掩码包装）
     */
    public ClientCertificateSpec(String origin, Path certPath, Path keyPath, Path pfxPath,
                                 byte[] cert, byte[] key, byte[] pfx, SecretValue passphrase) {
        if (origin == null || origin.isBlank()) {
            throw new IllegalArgumentException("ClientCertificateSpec.origin must not be blank");
        }
        boolean pemPresent = certPath != null || keyPath != null || cert != null || key != null;
        boolean pfxPresent = pfxPath != null || pfx != null;
        if (pemPresent && pfxPresent) {
            throw new IllegalArgumentException(
                    "Client certificate must be either cert+key or pfx, not both");
        }
        if (!pemPresent && !pfxPresent) {
            throw new IllegalArgumentException(
                    "Client certificate requires cert+key or pfx (all were empty)");
        }
        rejectPathAndInline(certPath, cert, "cert");
        rejectPathAndInline(keyPath, key, "key");
        rejectPathAndInline(pfxPath, pfx, "pfx");
        if (pemPresent) {
            requireSingleSelection(certPath != null, cert != null, "cert");
            requireSingleSelection(keyPath != null, key != null, "key");
        } else {
            requireSingleSelection(pfxPath != null, pfx != null, "pfx");
        }
        checkReadable(certPath, "certPath");
        checkReadable(keyPath, "keyPath");
        checkReadable(pfxPath, "pfxPath");

        this.origin = origin.trim();
        this.certPath = certPath;
        this.keyPath = keyPath;
        this.pfxPath = pfxPath;
        this.cert = copy(cert);
        this.key = copy(key);
        this.pfx = copy(pfx);
        this.passphrase = passphrase == null ? SecretValue.empty() : passphrase;
    }

    private static void rejectPathAndInline(Path path, byte[] inline, String field) {
        if (path != null && inline != null) {
            throw new IllegalArgumentException(
                    "Client certificate " + field + " path and inline bytes are mutually exclusive");
        }
    }

    private static void requireSingleSelection(boolean pathSet, boolean inlineSet, String field) {
        if (!pathSet && !inlineSet) {
            throw new IllegalArgumentException("Client certificate " + field + " is required");
        }
    }

    private static void checkReadable(Path path, String field) {
        if (path == null) {
            return;
        }
        if (!Files.exists(path) || !Files.isReadable(path) || Files.isDirectory(path)) {
            // 不回显路径本身（诊断只登记 origin / 字段名），避免证书文件位置随异常进入日志。
            throw new IllegalArgumentException(
                    "Client certificate " + field + " is not an existing readable file");
        }
    }

    private static byte[] copy(byte[] bytes) {
        return bytes == null ? null : Arrays.copyOf(bytes, bytes.length);
    }

    public String origin() {
        return origin;
    }

    public Path certPath() {
        return certPath;
    }

    public Path keyPath() {
        return keyPath;
    }

    public Path pfxPath() {
        return pfxPath;
    }

    /** 内联证书字节的防御性副本（通常为空）。 */
    public byte[] cert() {
        return copy(cert);
    }

    /** 内联私钥字节的防御性副本（通常为空）。 */
    public byte[] key() {
        return copy(key);
    }

    /** 内联 PFX 字节的防御性副本（通常为空）。 */
    public byte[] pfx() {
        return copy(pfx);
    }

    public SecretValue passphrase() {
        return passphrase;
    }

    /** 只登记 origin 与模式；路径、字节与口令一律不出现在诊断输出中。 */
    @Override
    public String toString() {
        String mode;
        if (pfxPath != null) {
            mode = "PFX_PATH";
        } else if (pfx != null) {
            mode = "PFX_BYTES";
        } else if (certPath != null) {
            mode = "PEM_PATH";
        } else {
            mode = "PEM_BYTES";
        }
        return "ClientCertificateSpec[origin=" + origin + ", mode=" + mode + ", passphrase=***]";
    }
}
