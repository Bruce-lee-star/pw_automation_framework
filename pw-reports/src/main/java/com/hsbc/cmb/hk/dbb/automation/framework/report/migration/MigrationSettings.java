package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

/**
 * Internal migration constants.
 *
 * <p>Only {@code api.compare.target.base-uri} is public configuration. The
 * orchestration variable {@code PW_API_COMPARE_PHASE} is written by the
 * framework itself for its own child run; snapshot directories are always
 * derived by the framework, with no directory handshake or tunable internal
 * configuration keys.</p>
 */
final class MigrationSettings {

    /** Internal phase handshake (also usable as JVM property in same-JVM tests). */
    static final String PHASE_PROPERTY = "pw.internal.compare.phase";
    static final String ENV_PHASE = "PW_API_COMPARE_PHASE";

    static final String DEFAULT_VOLATILE_FIELDS =
            "date,server,x-request-id,x-trace-id,traceparent,host";
    static final String DEFAULT_VOLATILE_JSON_PATHS =
            "$..timestamp,$..time,$..traceId,$..requestId,$..nonce,$..serverTime";
    static final int DEFAULT_PREVIEW_BYTES = 256;
    static final int DEFAULT_FLUSH_RECORDS = 200;
    static final int DEFAULT_NODE_BUDGET = 200_000;

    private MigrationSettings() {
    }

    /** Current orchestration phase; property wins (tests), then explicit env (child process). */
    static String phase() {
        String value = System.getProperty(PHASE_PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(ENV_PHASE);
        }
        return value == null ? "" : value.trim();
    }
}