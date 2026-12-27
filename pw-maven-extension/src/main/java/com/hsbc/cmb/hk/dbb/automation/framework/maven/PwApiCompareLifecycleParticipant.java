package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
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

    private static final List<String> MASKED_FLAGS = List.of(
            "skipTests", "skipITs", "maven.test.skip", "maven.clean.skip", "maven.failsafe.skip");

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        afterProjectsRead(session, System.getenv());
    }

    void afterProjectsRead(MavenSession session, Map<String, String> env) throws MavenExecutionException {
        if (ReactorCompareCoordinator.isChildRound(env)) {
            return;
        }
        String target = ApiCompareConfig.targetBaseUri();
        if (target == null || target.trim().isEmpty()) {
            return;
        }
        try {
            List<String> args = resolveArgs(session, env);
            if (!MavenCommandLine.parse(args).hasBuildGoals()) {
                // clean-only / 无测试生命周期目标：保留外层原生命令，不能屏蔽 clean。
                return;
            }
            ReactorContext context = buildContext(session, env, target.trim(), args);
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

    static List<String> resolveArgs(MavenSession session, Map<String, String> env) {
        MavenExecutionRequest request = session.getRequest();
        String rawArgs = env.get("MAVEN_CMD_LINE_ARGS");
        return (rawArgs == null || rawArgs.isBlank())
                ? fallbackArgs(session, request)
                : tokenize(rawArgs);
    }

    private static ReactorContext buildContext(MavenSession session, Map<String, String> env,
                                               String target, List<String> args) {
        MavenExecutionRequest request = session.getRequest();
        Path root = resolveRoot(session, request);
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

    static Path resolveReportRoot(MavenSession session, Map<String, String> env, Path root) {
        // 与 ApiCompareConfig / 单轮报告同口径：统一配置层（系统属性 → 环境变量 → 配置文件）。
        // 忽略 pw.properties 的 pw.report.output 会让对比报告落到 target/reports，与单轮报告割裂。
        String configured = firstNonBlank(
                session.getUserProperties().getProperty(ReactorCompareCoordinator.PROP_REPORT_OUTPUT),
                ConfigReader.getProperty(ReactorCompareCoordinator.PROP_REPORT_OUTPUT),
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

    static List<String> fallbackArgs(MavenSession session, MavenExecutionRequest request) {
        List<String> args = new ArrayList<>();
        if (request.isOffline()) {
            args.add("-o");
        }
        if (request.isUpdateSnapshots()) {
            args.add("-U");
        }
        List<String> projects = new ArrayList<>();
        if (request.getSelectedProjects() != null) {
            projects.addAll(request.getSelectedProjects());
        }
        if (request.getExcludedProjects() != null) {
            for (String excluded : request.getExcludedProjects()) {
                projects.add("!" + excluded);
            }
        }
        if (!projects.isEmpty()) {
            args.add("-pl");
            args.add(String.join(",", projects));
        }
        List<String> profiles = new ArrayList<>();
        if (request.getActiveProfiles() != null) {
            profiles.addAll(request.getActiveProfiles());
        }
        if (request.getInactiveProfiles() != null) {
            for (String inactive : request.getInactiveProfiles()) {
                profiles.add("!" + inactive);
            }
        }
        if (!profiles.isEmpty()) {
            args.add("-P");
            args.add(String.join(",", profiles));
        }
        if (request.getResumeFrom() != null && !request.getResumeFrom().isBlank()) {
            args.add("-rf");
            args.add(request.getResumeFrom());
        }
        String make = request.getMakeBehavior();
        if (MavenExecutionRequest.REACTOR_MAKE_UPSTREAM.equals(make)
                || MavenExecutionRequest.REACTOR_MAKE_BOTH.equals(make)) {
            args.add("-am");
        }
        if (MavenExecutionRequest.REACTOR_MAKE_DOWNSTREAM.equals(make)
                || MavenExecutionRequest.REACTOR_MAKE_BOTH.equals(make)) {
            args.add("-amd");
        }
        if (request.getDegreeOfConcurrency() > 1) {
            args.add("-T");
            args.add(String.valueOf(request.getDegreeOfConcurrency()));
        }
        addFile(args, "-f", request.getPom());
        addFile(args, "-s", request.getUserSettingsFile());
        addFile(args, "-gs", request.getGlobalSettingsFile());
        addFile(args, "-t", request.getUserToolchainsFile());
        addFile(args, "-gt", request.getGlobalToolchainsFile());
        Properties user = request.getUserProperties();
        if (user != null) {
            for (String name : user.stringPropertyNames()) {
                if (MASKED_FLAGS.contains(name)) {
                    continue;
                }
                args.add("-D" + name + "=" + user.getProperty(name));
            }
        }
        List<String> goals = request.getGoals();
        if (goals != null) {
            args.addAll(goals);
        }
        return args;
    }

    private static void addFile(List<String> args, String option, File file) {
        if (file != null) {
            args.add(option);
            // Maven CLI options are platform-neutral; normalize Windows separators for stable args.
            args.add(file.getPath().replace('\\', '/'));
        }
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