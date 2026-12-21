package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

/**
 * 框架自有的 WebAuthn 虚拟凭据规格（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p>Playwright 1.65 事实：{@code Credentials.create(rpId)} 只给 rpId 时会生成 P-256 discoverable
 * credential；导入已知凭据则必须同时提供 {@code id / userHandle / privateKey / publicKey} 四项，
 * 且需 {@code install()} 才对当前与未来页面生效。本类在构造期钉住这两种互斥形态，非法组合 fail-fast。</p>
 *
 * <p>私钥以 {@link SecretValue} 承载，{@link #toString()} 只输出 rpId 与模式，不回显私钥 / userHandle。</p>
 */
public final class WebAuthnCredentialSpec {

    private final String rpId;
    private final String id;
    private final String userHandle;
    private final SecretValue privateKey;
    private final String publicKey;
    private final int signCount;
    private final boolean generated;

    /** 只给 rpId：生成 P-256 discoverable credential。 */
    public WebAuthnCredentialSpec(String rpId) {
        this(rpId, null, null, null, null, 0);
    }

    /** 只给 rpId：生成 P-256 discoverable credential（语义化工厂）。 */
    public static WebAuthnCredentialSpec generated(String rpId) {
        return new WebAuthnCredentialSpec(rpId);
    }

    /**
     * 导入已知凭据：四项必须齐全（缺一即 fail-fast），signCount 为已观察到的签名计数器初值。
     */
    public WebAuthnCredentialSpec(String rpId, String id, String userHandle,
                                  SecretValue privateKey, String publicKey, int signCount) {
        if (rpId == null || rpId.isBlank()) {
            throw new IllegalArgumentException("WebAuthn rpId must not be blank");
        }
        if (signCount < 0) {
            throw new IllegalArgumentException("WebAuthn signCount must not be negative");
        }
        boolean hasId = isPresent(id);
        boolean hasUserHandle = isPresent(userHandle);
        boolean hasPrivateKey = privateKey != null && !privateKey.isEmpty();
        boolean hasPublicKey = isPresent(publicKey);
        boolean anyImportField = hasId || hasUserHandle || hasPrivateKey || hasPublicKey;
        boolean allImportFields = hasId && hasUserHandle && hasPrivateKey && hasPublicKey;
        if (anyImportField && !allImportFields) {
            throw new IllegalArgumentException(
                    "WebAuthn imported credential requires id, userHandle, privateKey and publicKey together");
        }
        this.rpId = rpId.trim();
        this.id = hasId ? id : null;
        this.userHandle = hasUserHandle ? userHandle : null;
        this.privateKey = hasPrivateKey ? privateKey : SecretValue.empty();
        this.publicKey = hasPublicKey ? publicKey : null;
        this.signCount = signCount;
        this.generated = !anyImportField;
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }

    public String rpId() {
        return rpId;
    }

    public String id() {
        return id;
    }

    public String userHandle() {
        return userHandle;
    }

    public SecretValue privateKey() {
        return privateKey;
    }

    public String publicKey() {
        return publicKey;
    }

    public int signCount() {
        return signCount;
    }

    public boolean isGenerated() {
        return generated;
    }

    /** 只登记 rpId 与模式；不泄露私钥 / userHandle / 凭据字节。 */
    @Override
    public String toString() {
        return "WebAuthnCredentialSpec[rpId=" + rpId
                + ", mode=" + (generated ? "GENERATED" : "IMPORTED") + ", secrets=***]";
    }
}
