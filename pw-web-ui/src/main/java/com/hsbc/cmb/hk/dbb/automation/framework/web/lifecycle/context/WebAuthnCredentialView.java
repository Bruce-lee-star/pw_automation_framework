package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

/**
 * 框架自有的 WebAuthn 虚拟凭据快照（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p>由 {@link WebAuthnCredentialsManager#capture(String)} 从当前 Context 的虚拟认证器读取，
 * 可交给 {@link WebAuthnCredentialsManager#addCaptured(WebAuthnCredentialView)} 在后续 Context
 * 重新播种。私钥走 {@link SecretValue}，{@link #toString()} 永不回显。</p>
 */
public final class WebAuthnCredentialView {

    private final String rpId;
    private final String id;
    private final String userHandle;
    private final SecretValue privateKey;
    private final String publicKey;
    private final int signCount;

    public WebAuthnCredentialView(String rpId, String id, String userHandle,
                                  SecretValue privateKey, String publicKey, int signCount) {
        if (rpId == null || rpId.isBlank()) {
            throw new IllegalArgumentException("WebAuthn rpId must not be blank");
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("WebAuthn credential id must not be blank");
        }
        if (privateKey == null || privateKey.isEmpty()) {
            throw new IllegalArgumentException("WebAuthn privateKey must not be empty");
        }
        if (publicKey == null || publicKey.isBlank()) {
            throw new IllegalArgumentException("WebAuthn publicKey must not be blank");
        }
        if (signCount < 0) {
            throw new IllegalArgumentException("WebAuthn signCount must not be negative");
        }
        this.rpId = rpId.trim();
        this.id = id;
        this.userHandle = userHandle;
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.signCount = signCount;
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

    /** 只输出元数据；userHandle / 私钥 / 公钥字节均不回显。 */
    @Override
    public String toString() {
        return "WebAuthnCredentialView[rpId=" + rpId + ", id=" + id
                + ", signCount=" + signCount + ", secrets=***]";
    }
}
