package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpApprovalKeys;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 分发清单的非对称签名：发布侧持私钥，安装/诊断侧只持公钥。
 *
 * <p>签名放在 {@code manifest.json.sig} 旁路文件，不写进 manifest，避免自指与 schema 升级；
 * 签名文件本身仍在 {@code SHA256SUMS} 覆盖范围内。私钥路径只从发布进程的
 * {@link #PRIVATE_KEY_PROPERTY} / {@link #PRIVATE_KEY_ENV} 读取，绝不进仓库或分发包。
 * 公钥默认从用户级信任目录读取，缺失即 fail-closed。</p>
 */
public final class McpManifestSignatures {

    public static final String SIGNATURE_FILE = "manifest.json.sig";
    /** 发布机私钥文件（Base64 PKCS#8），只用于构建期。 */
    public static final String PRIVATE_KEY_PROPERTY = "pw.mcp.dist.signingKeyFile";
    public static final String PRIVATE_KEY_ENV = "PW_MCP_DIST_SIGNING_KEY_FILE";
    /** 发布机公钥文件（Base64 X.509），不是秘密，可随发布渠道分发。 */
    public static final String PUBLIC_KEY_PROPERTY = "pw.mcp.dist.publicKeyFile";
    public static final String PUBLIC_KEY_ENV = "PW_MCP_DIST_PUBLIC_KEY_FILE";
    /** 私钥在用户目录下的默认相对位置（{@code ~/.pw/signing/...}）。 */
    public static final String PRIVATE_KEY_RELATIVE = "signing/pw-mcp-dist-private.key";
    /** 公钥在用户目录下的默认相对位置（{@code ~/.pw/mcp-trust/...}）。 */
    public static final String PUBLIC_KEY_RELATIVE = "mcp-trust/pw-mcp-dist-public.key";

    private static final String ALGORITHM = "SHA256withRSA";
    private static final String KEY_ALGORITHM = "RSA";

    private McpManifestSignatures() {
    }

    /** 构建期对 manifest 原始字节签名；私钥文件缺失时拒绝继续。 */
    public static void sign(Path root, Path privateKeyFile) throws IOException {
        Path manifest = root.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            throw McpDistributionException.input("missing " + manifest + ", cannot sign");
        }
        if (privateKeyFile == null || !Files.isRegularFile(privateKeyFile)) {
            throw McpDistributionException.environment("manifest signing key not found: " + privateKeyFile
                    + "; set " + PRIVATE_KEY_PROPERTY + " or " + PRIVATE_KEY_ENV);
        }
        try {
            Signature signer = Signature.getInstance(ALGORITHM);
            signer.initSign(privateKey(privateKeyFile));
            signer.update(Files.readAllBytes(manifest));
            String encoded = Base64.getEncoder().encodeToString(signer.sign());
            Files.writeString(root.resolve(SIGNATURE_FILE), encoded + "\n", StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("manifest signing failed", e);
        }
    }

    /** 安装/诊断期验签；签名或公钥缺失、不匹配一律拒绝。 */
    public static void verify(Path root) throws IOException {
        Path manifest = root.resolve("manifest.json");
        Path signatureFile = root.resolve(SIGNATURE_FILE);
        Path publicKeyFile = configuredPublicKeyFile();
        if (!Files.isRegularFile(manifest) || !Files.isRegularFile(signatureFile)) {
            throw McpDistributionException.input("manifest or " + SIGNATURE_FILE + " is missing; install and start are refused");
        }
        if (!Files.isRegularFile(publicKeyFile)) {
            throw McpDistributionException.environment("MCP distribution public key not found: " + publicKeyFile
                    + "; set " + PUBLIC_KEY_PROPERTY + " or " + PUBLIC_KEY_ENV);
        }
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(publicKey(publicKeyFile));
            verifier.update(Files.readAllBytes(manifest));
            byte[] signature = Base64.getMimeDecoder()
                    .decode(Files.readString(signatureFile, StandardCharsets.UTF_8).trim());
            if (!verifier.verify(signature)) {
                throw McpDistributionException.input("manifest signature does not match the public key; the distribution may be tampered with");
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw McpDistributionException.input("invalid manifest signature: " + e.getMessage());
        }
    }

    /**
     * 构建期私钥路径：默认放在用户目录的 {@code .pw/signing} 下，与运行期公钥的
     * {@code .pw/mcp-trust} 对称——都不绑死某台机器的盘符。
     *
     * <p>仍然 fail-closed：默认文件不存在时 {@link #sign} 直接报错，不会因为"没配路径"就跳过签名。</p>
     */
    public static Path configuredPrivateKeyFile() {
        String raw = System.getProperty(PRIVATE_KEY_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(PRIVATE_KEY_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return McpGovernanceConfig.runtimeHome().resolve(PRIVATE_KEY_RELATIVE);
        }
        return Path.of(raw.trim());
    }

    /** 运行期公钥路径：用户级信任目录兜底，不落在业务仓库内。 */
    public static Path configuredPublicKeyFile() {
        String raw = System.getProperty(PUBLIC_KEY_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(PUBLIC_KEY_ENV);
        }
        return raw == null || raw.isBlank()
                ? McpGovernanceConfig.runtimeHome().resolve(PUBLIC_KEY_RELATIVE)
                : Path.of(raw.trim());
    }

    private static PrivateKey privateKey(Path file) throws IOException, GeneralSecurityException {
        //  私钥只要能被执行签名的机器上的其它用户读到，整套"清单签名"就不再是信任锚。
        //  与审批密钥共用同一套收紧实现（POSIX 上 rw-------，不支持 POSIX 的盘靠 ACL）。
        McpApprovalKeys.tightenPermissions(file);
        byte[] der = Base64.getMimeDecoder().decode(Files.readString(file, StandardCharsets.UTF_8).trim());
        return KeyFactory.getInstance(KEY_ALGORITHM).generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static PublicKey publicKey(Path file) throws IOException, GeneralSecurityException {
        byte[] der = Base64.getMimeDecoder().decode(Files.readString(file, StandardCharsets.UTF_8).trim());
        return KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(new X509EncodedKeySpec(der));
    }
}
