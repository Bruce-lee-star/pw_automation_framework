package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Maven Core Extension entry point.
 *
 * <p>Loaded through {@code .mvn/extensions.xml}. It runs at {@code afterProjectsRead}, which is
 * before any lifecycle mojo executes, so it can mask the outer test/clean lifecycle, execute the
 * two isolated rounds serially, publish the comparison report and propagate failures.</p>
 */
public final class PwApiCompareLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        Map<String, String> env = System.getenv();
        if (ReactorCompareCoordinator.isChildRound(env)) {
            return;
        }
        String target = ApiCompareConfig.targetBaseUri();
        if (target == null || target.trim().isEmpty()) {
            return;
        }
        try {
            ReactorContext context = buildContext(session, env, target.trim());
            maskOuterLifecycle(session);
            int exit = new ReactorCompareCoordinator(new ProcessRoundRunner()).coordinate(context);
            if (exit != 0) {
                throw new MavenExecutionException(
                        "API migration comparison failed with exit code " + exit, (Throwable) null);
            }
        } catch (MavenExecutionException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MavenExecutionException("API migration comparison interrupted", e);
        } catch (Exception e) {
            throw new MavenExecutionException("API migration comparison failed: " + e.getMessage(), e);
        }
    }

    private static ReactorContext buildContext(MavenSession session, Map<String, String> env, String target) {
        MavenExecutionRequest request = session.getRequest();
        Path root = resolveRoot(session, request);
        String rawArgs = env.get("MAVEN_CMD_LINE_ARGS");
        List<String> args = (rawArgs == null || rawArgs.isBlank())
                ? fallbackArgs(session, request)
                : tokenize(rawArgs);
        Path executable = MavenCommandLine.resolveExecutable(root, env::get);
        Path reportRoot = resolveReportRoot(session, env, root);
        String baseline = ApiCompareConfig.baselineBaseUri();
        return new ReactorContext(root, reportRoot, executable, args, new LinkedHashMap<>(env),
                target, baseline);
    }

    private static Path resolveRoot(MavenSession session, MavenExecutionRequest request) {
        String dir = session.getExecutionRootDirectory();
        if (dir == null || dir.isBlank()) {
            File base = request.getMultiModuleProjectDirectory();
            if (base == null && session.getTopLevelProject() != null) {
                base = session.getTopLevelProject().getBasedir();
            }
            if (base == null) {
                base = new File(request.getBaseDirectory() == null ? "." : request.getBaseDirectory());
            }
            dir = base.getAbsolutePath();
        }
        return Path.of(dir).toAbsolutePath().normalize();
    }

    private static Path resolveReportRoot(MavenSession session, Map<String, String> env, Path root) {
        String configured = firstNonBlank(
                session.getUserProperties().getProperty(ReactorCompareCoordinator.PROP_REPORT_OUTPUT),
                System.getProperty(ReactorCompareCoordinator.PROP_REPORT_OUTPUT),
                env.get(ReactorCompareCoordinator.ENV_REPORT_OUTPUT));
        Path candidate = configured == null || configured.isBlank()
                ? root.resolve("target").resolve("reports")
                : Path.of(configured);
        if (!candidate.isAbsolute()) {
            candidate = root.resolve(candidate);
        }
        return candidate.toAbsolutePath().normalize();
    }

    /**
     * The outer Maven lifecycle must not run tests or clean directories after the extension has
     * already executed the real rounds in isolated report roots. Since extension runs in the
     * Reactor JVM, masking through Maven/user/system properties makes Surefire, Failsafe and Clean
     * skip their executions while leaving harmless compile/package phases intact.
     */
    static void maskOuterLifecycle(MavenSession session) {
        Properties user = session.getUserProperties();
        Properties requestUser = session.getRequest().getUserProperties();
        Properties system = session.getSystemProperties();
        String[][] flags = {
                {"skipTests", "true"},
                {"skipITs", "true"},
                {"maven.test.skip", "true"},
                {"maven.clean.skip", "true"},
                {"maven.failsafe.skip", "true"}
        };
        for (String[] flag : flags) {
            if (user != null) {
                user.setProperty(flag[0], flag[1]);
            }
            if (requestUser != null) {
                requestUser.setProperty(flag[0], flag[1]);
            }
            if (system != null) {
                system.setProperty(flag[0], flag[1]);
            }
        }
    }

    private static List<String> fallbackArgs(MavenSession session, MavenExecutionRequest request) {
        List<String> args = new ArrayList<>();
        if (request.isOffline()) {
            args.add("-o");
        }
        Properties user = request.getUserProperties();
        if (user != null) {
            for (String name : user.stringPropertyNames()) {
                args.add("-D" + name + "=" + user.getProperty(name));
            }
        }
        List<String> goals = request.getGoals();
        if (goals != null) {
            args.addAll(goals);
        }
        return args;
    }

    static List<String> tokenize(String commandLine) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        boolean started = false;
        for (int i = 0; i < commandLine.length(); i++) {
            char c = commandLine.charAt(i);
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                started = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                started = true;
                continue;
            }
            if (!inDouble && !inSingle && Character.isWhitespace(c)) {
                if (started) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
                continue;
            }
            if (c == '\\' && i + 1 < commandLine.length()
                    && (commandLine.charAt(i + 1) == '"' || commandLine.charAt(i + 1) == '\'')) {
                current.append(commandLine.charAt(++i));
                started = true;
                continue;
            }
            current.append(c);
            started = true;
        }
        if (started) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}