package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import java.io.IOException;

/** Executes one child Maven invocation and returns its process exit code. */
@FunctionalInterface
public interface RoundRunner {

    int run(RoundInvocation invocation) throws IOException, InterruptedException;
}