package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of the Maven Reactor invocation needed by the comparison coordinator.
 *
 * <p>All fields are derived from the running Reactor session and the public compare configuration;
 * no user-configured phase or snapshot-directory parameters exist.</p>
 */
public record ReactorContext(
        Path root,
        Path finalReportRoot,
        Path mavenExecutable,
        List<String> mavenArgs,
        Map<String, String> environment,
        String targetBaseUri,
        String baselineBaseUri) {

    public ReactorContext {
        mavenArgs = mavenArgs == null ? List.of() : List.copyOf(mavenArgs);
        environment = environment == null ? Map.of() : Map.copyOf(environment);
    }
}