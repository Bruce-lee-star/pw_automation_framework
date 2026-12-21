package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

/**
 * 框架自有的敏感字符串包装（口令 / 私钥 / userHandle）。
 *
 * <p><b>与 pw-core 工具类的分工</b>：{@code com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretValue}
 * 是<b>静态解密工具</b>（{@code ENC(...)} / 裸 base64 的透明解密）；本类持有解密后的值，并承担
 * 「<b>任何 toString / 日志 / 报告路径都不回显明文</b>」的契约。{@link #of(String)} 内部委托该工具，
 * 因此业务代码直接传入 {@code ENC(...)} 与配置文件读取走的是同一套解密语义。</p>
 *
 * <p>本类是不可变值对象，不提供 {@code equals/hashCode}（避免任何形式的秘密比较落入日志或断言输出）。</p>
 */
public final class SecretValue {

    private final String value;

    private SecretValue(String value) {
        this.value = value;
    }

    /**
     * 包装敏感值；{@code ENC(...)} 按项目既有 SecretValue 语义透明解密，{@code null} 归一为空串。
     */
    public static SecretValue of(String raw) {
        String decrypted = com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretValue
                .decryptIfNeeded(raw);
        return new SecretValue(decrypted == null ? "" : decrypted);
    }

    /**
     * 包装运行期字面量敏感值（如驱动返回的私钥）：不走配置解密启发式，避免恰好形似
     * {@code ENC(...)} / 裸 base64 的运行时值被误解密或触发无意义告警。
     */
    public static SecretValue ofLiteral(String raw) {
        return new SecretValue(raw == null ? "" : raw);
    }

    /** 空敏感值（未配置口令 / 未配置私钥时使用）。 */
    public static SecretValue empty() {
        return new SecretValue("");
    }

    /** 仅在真正下发给驱动时调用（如 {@code ClientCertificate.setPassphrase} / {@code CreateOptions.setPrivateKey}）。 */
    public String reveal() {
        return value;
    }

    /** 是否为空串。 */
    public boolean isEmpty() {
        return value.isEmpty();
    }

    /** 定长掩码，绝不泄露原值或长度。 */
    @Override
    public String toString() {
        return "SecretValue[***]";
    }
}
