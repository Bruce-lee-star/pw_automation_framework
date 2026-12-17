package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 请求头随机值形态。
 *
 * <p>只做“值形态识别”，不是安全脱敏：命中后由比较器在比较前归一为固定标记，
 * header 本身存在/缺失仍按结构差异处理。</p>
 */
public final class ValuePattern {

    public static final ValuePattern UUID = new ValuePattern(
            "UUID",
            Pattern.compile("^(?:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{32})$",
                    Pattern.CASE_INSENSITIVE));

    public static final ValuePattern HEX_32 = new ValuePattern(
            "HEX_32",
            Pattern.compile("^[0-9a-f]{32}$", Pattern.CASE_INSENSITIVE));

    public static final ValuePattern NUMERIC = new ValuePattern(
            "NUMERIC",
            Pattern.compile("^[0-9]+$"));

    private final String token;
    private final Pattern pattern;

    private ValuePattern(String token, Pattern pattern) {
        this.token = token;
        this.pattern = pattern;
    }

    /** 自定义正则；空正则直接拒绝，避免生成永远不匹配或误匹配的规则。 */
    public static ValuePattern custom(String regex) {
        Objects.requireNonNull(regex, "regex");
        if (regex.isBlank()) {
            throw new IllegalArgumentException("regex must not be blank");
        }
        return new ValuePattern(regex, Pattern.compile(regex));
    }

    /** 从快照 token 还原；内置名按内置处理，其余按自定义正则处理。 */
    public static ValuePattern fromToken(String token) {
        Objects.requireNonNull(token, "token");
        return switch (token) {
            case "UUID" -> UUID;
            case "HEX_32" -> HEX_32;
            case "NUMERIC" -> NUMERIC;
            default -> custom(token);
        };
    }

    /** 快照与报告里使用的稳定标识。 */
    public String token() {
        return token;
    }

    public boolean matches(String value) {
        return value != null && pattern.matcher(value).matches();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ValuePattern that && token.equals(that.token);
    }

    @Override
    public int hashCode() {
        return token.hashCode();
    }

    @Override
    public String toString() {
        return token;
    }
}
