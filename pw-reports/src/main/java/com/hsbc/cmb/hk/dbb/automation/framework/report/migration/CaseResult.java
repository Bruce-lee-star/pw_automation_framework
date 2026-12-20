package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import java.util.Locale;

/**
 * Independent case-result classification for the migration report.
 *
 * <p>The raw status string in the report is normalised into these four states
 * plus UNKNOWN. Missing or unrecognised statuses fall into UNKNOWN and are
 * treated as incomplete evidence, never silently as a pass.
 */
public enum CaseResult {

    /** The case passed. */
    PASS,
    /** An assertion failed. */
    FAIL,
    /** Skipped, pending or ignored. */
    SKIP,
    /** An execution error, not an assertion failure. */
    ERROR,
    /** Status missing or unrecognised; excluded from pass judgement. */
    UNKNOWN;

    /**
     * Normalise a report status string into the four states.
     *
     * @param raw raw status from the report, may be null or blank
     * @return the matching state, or UNKNOWN when not recognised
     */
    public static CaseResult from(final String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "SUCCESS", "PASSED", "PASS" -> PASS;
            case "FAILURE", "FAILED", "FAIL" -> FAIL;
            case "ERROR", "BROKEN", "COMPROMISED", "UNSUCCESSFUL" -> ERROR;
            // JUnit assumption aborted 是前提不满足的主动中止，企业级口径与 SKIP 同类；
            // 记 ERROR 会把“未执行完成”误报成执行缺陷。
            case "ABORTED", "SKIPPED", "PENDING", "IGNORED", "UNDEFINED" -> SKIP;
            default -> UNKNOWN;
        };
    }
}
