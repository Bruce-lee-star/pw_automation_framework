package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Production runner: starts the child Maven process, streams combined stdout/stderr to both the
 * console and the round log file, and returns the exit code.
 */
final class ProcessRoundRunner implements RoundRunner {

    @Override
    public int run(RoundInvocation invocation) throws IOException, InterruptedException {
        Path log = invocation.logFile();
        if (log != null) {
            Path parent = log.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        }
        ProcessBuilder builder = new ProcessBuilder(invocation.command());
        builder.directory(invocation.workingDirectory().toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.putAll(invocation.environment());

        System.out.println("[pw-api-compare] starting " + invocation.label()
                + " in " + invocation.workingDirectory());
        Process process = builder.start();
        Thread pump = new Thread(() -> pump(process.getInputStream(), log, invocation.label()),
                "pw-api-compare-" + invocation.label() + "-output");
        pump.setDaemon(true);
        pump.start();
        int exit;
        try {
            exit = process.waitFor();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            pump.join(5_000L);
            Thread.currentThread().interrupt();
            throw e;
        }
        // 子进程退出但孙进程仍持有 stdout 时，pump 可能永不结束；有界等待避免编排线程挂死。
        pump.join(30_000L);
        if (pump.isAlive()) {
            System.out.println("[pw-api-compare] output pump still active for " + invocation.label());
        }
        System.out.println("[pw-api-compare] finished " + invocation.label() + " exit=" + exit);
        return exit;
    }

    private static void pump(InputStream in, Path logFile, String label) {
        try (InputStream stream = in;
             OutputStream file = logFile == null ? OutputStream.nullOutputStream() : Files.newOutputStream(logFile)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                System.out.write(buffer, 0, read);
                System.out.flush();
                file.write(buffer, 0, read);
                file.flush();
            }
        } catch (IOException e) {
            System.out.println("[pw-api-compare] output pump failed for " + label + ": " + e.getMessage());
        }
    }
}