package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Description of one child Maven invocation (clean step, Baseline round or Target round).
 */
public record RoundInvocation(
        String label,
        List<String> command,
        Path workingDirectory,
        Map<String, String> environment,
        Path logFile) {

    public RoundInvocation {
        command = List.copyOf(command);
        environment = Map.copyOf(environment);
    }
}