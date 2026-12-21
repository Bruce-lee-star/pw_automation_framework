package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;

import java.util.Objects;

/**
 * 场景级 WebAuthn 门面（公开签名不出现 Playwright 类型）。
 *
 * <p>推荐在场景内 Context 已创建后调用 {@link Scenario#use()}：立即安装到当前活跃 Context，
 * 不进入待播种队列，因此不会遗留到下一场景。只在需要预播种下一次 Context 时使用
 * {@link Scenario#useInNextContext()}（沿用 {@link WebAuthnCredentialsManager} 的一次性队列语义）。</p>
 *
 * <pre>{@code
 * // 场景内：确保 Context 已创建（例如首次 getContext/getPage 后）
 * WebAuthn.passkey("example.com").use();
 *
 * // 或导入已有凭据
 * WebAuthn.credential(spec).use();
 * }</pre>
 */
public final class WebAuthn {

    private WebAuthn() {
    }

    /** 生成一个 P-256 discoverable passkey 场景描述。 */
    public static Scenario passkey(String rpId) {
        return new Scenario(WebAuthnCredentialSpec.generated(rpId));
    }

    /** 使用指定凭据规格创建场景描述。 */
    public static Scenario credential(WebAuthnCredentialSpec spec) {
        return new Scenario(Objects.requireNonNull(spec, "spec"));
    }

    /** 链式场景描述；{@link #use()} 立即作用于当前活跃 Context。 */
    public static final class Scenario {

        private final WebAuthnCredentialSpec spec;

        private Scenario(WebAuthnCredentialSpec spec) {
            this.spec = spec;
        }

        /** 凭据规格（只读；toString 已隐藏敏感字段）。 */
        public WebAuthnCredentialSpec spec() {
            return spec;
        }

        /**
         * 立即安装到当前线程绑定的活跃 Context；无活跃 Context 或驱动失败时 fail-fast。
         * 若当前尚未创建 Context，先调用 {@link PlaywrightManager#getContext()} 或等待页面初始化后再调用。
         */
        public void use() {
            WebAuthnCredentialsManager.getInstance().applyToActiveContext(spec);
        }

        /**
         * 显式登记到“下一次创建 Context”时播种（兼容既有一次性队列语义；跨场景前需自行确认生命周期）。
         */
        public void useInNextContext() {
            WebAuthnCredentialsManager.getInstance().add(spec);
        }
    }
}