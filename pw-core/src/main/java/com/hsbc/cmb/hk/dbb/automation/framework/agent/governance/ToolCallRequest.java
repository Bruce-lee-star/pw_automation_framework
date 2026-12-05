package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

/**
 * 进入治理边界的一次工具调用请求。
 *
 * <p>本对象刻意只携带已脱敏 / 已摘要的信息：{@code argumentDigests} 是逐参数的<b>原始字节摘要</b>
 * （SHA-256，不含明文，也不做脱敏截断——截断会让不同请求算出同一个指纹），
 * 不保存原始凭据、源码或页面内容。{@link #fingerprint()} 给出稳定请求指纹，用于审批绑定与审计关联。</p>
 */
public record ToolCallRequest(
        String tool,
        String source,
        ToolRisk risk,
        String sessionId,
        String principal,
        Map<String, String> attributes,
        Map<String, String> argumentDigests) {

    /** 规范化不可变输入；风险等级缺失时按最高风险处理。 */
    public ToolCallRequest {
        tool = blankToNull(tool);
        source = blankToNull(source);
        sessionId = blankToNull(sessionId);
        principal = blankToNull(principal);
        risk = risk == null ? ToolRisk.CRITICAL : risk;
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        argumentDigests = argumentDigests == null ? Map.of() : Map.copyOf(argumentDigests);
    }

    /** 稳定 SHA-256 请求指纹，供一次性审批绑定和审计去重使用。 */
    public String fingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonicalForm().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the governance boundary", e);
        }
    }

    /** 读取一个上下文属性；缺失返回 {@code null}。 */
    public String attribute(String key) {
        return attributes.get(key);
    }

    private String canonicalForm() {
        StringJoiner joiner = new StringJoiner("|");
        append(joiner, "tool", tool);
        append(joiner, "source", source);
        append(joiner, "risk", risk.name());
        append(joiner, "sessionId", sessionId);
        append(joiner, "principal", principal);
        appendMap(joiner, "attributes", attributes);
        appendMap(joiner, "arguments", argumentDigests);
        return joiner.toString();
    }

    private static void appendMap(StringJoiner joiner, String prefix, Map<String, String> values) {
        values.keySet().stream().sorted()
                .filter(key -> !key.startsWith("_"))
                .forEach(key -> append(joiner, prefix + "." + key, values.get(key)));
    }

    private static void append(StringJoiner joiner, String key, String value) {
        Objects.requireNonNull(key, "key");
        String safe = value == null ? "" : value;
        joiner.add(key + "=" + safe.length() + ":" + safe);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
