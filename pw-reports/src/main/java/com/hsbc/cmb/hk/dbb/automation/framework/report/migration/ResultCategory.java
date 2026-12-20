package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

/**
 * Category tag answering what happened to a result entry.
 *
 * <p>Orthogonal to DiffClass (by severity): this enum answers added / missing /
 * duplicate pairing / incomplete evidence / plain mismatch / match. It does
 * not alter the existing verdict logic and is never merged into the API
 * contract diff counters.
 */
public enum ResultCategory {

    /** Both sides agree; only used for case-result diffs. */
    MATCH,
    /** A plain value difference. */
    MISMATCH,
    /** Added on the candidate side (API_EXTRA / FIELD_EXTRA or new case). */
    ADDED,
    /** Missing on the candidate side (API_MISSING / FIELD_MISSING, or a case). */
    MISSING,
    /** Duplicate pairing under the same key. */
    DUPLICATE,
    /** Evidence incomplete, no reliable conclusion. */
    INCOMPLETE_EVIDENCE
}
