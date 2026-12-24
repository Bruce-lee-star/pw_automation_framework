package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl;

/**
 * 条件字段操作：当响应中 {@code whenPath} 的取值满足 {@code op} 与 {@code expected} 时，
 * 才对 {@code action} 指定的目标路径执行 SET / ADD / REMOVE；不满足则保留原值。
 *
 * <p>仅适用于 JSON 响应体（条件读取与目标操作均为 JSONPath）；非 JSON 响应 → 跳过并记录 failure。
 */
public record ConditionalField(String whenPath, ConditionOp op, Object expected, BodyOp action) {

    /** 条件操作符（由 DSL 语句生成，调用方无需手写操作符字符串）。 */
    public enum ConditionOp {
        EQUALS,
        NOT_EQUALS,
        CONTAINS,
        NOT_CONTAINS,
        REGEX,
        EXISTS,
        NOT_EXISTS,
        GT,
        LT,
        GTE,
        LTE
    }

    public ConditionalField {
        if (whenPath == null || whenPath.isBlank()) {
            throw new IllegalArgumentException("whenPath must not be blank");
        }
        if (op == null) {
            throw new IllegalArgumentException("op must not be null");
        }
        if (action == null) {
            throw new IllegalArgumentException("action must not be null");
        }
    }
}