package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Parses the outer Maven command line into options and lifecycle goals so child builds can be
 * rebuilt without replaying {@code clean} in the Baseline/Target rounds.
 */
public final class MavenCommandLine {

    private static final Set<String> OPTIONS_WITH_SEPARATE_VALUE = Set.of(
            "-f", "--file", "-pl", "--projects", "-P", "--activate-profiles",
            "-s", "--settings", "-gs", "--global-settings", "-T", "--threads",
            "-rf", "--resume-from", "-l", "--log-file", "-gt", "--global-toolchains",
            "-t", "--toolchains", "-D", "--define");

    private final List<String> options;
    private final List<String> goals;
    private final boolean cleanRequested;

    private MavenCommandLine(List<String> options, List<String> goals, boolean cleanRequested) {
        this.options = List.copyOf(options);
        this.goals = List.copyOf(goals);
        this.cleanRequested = cleanRequested;
    }

    public static MavenCommandLine parse(List<String> args) {
        List<String> options = new ArrayList<>();
        List<String> goals = new ArrayList<>();
        boolean clean = false;
        if (args == null) {
            return new MavenCommandLine(options, goals, false);
        }
        for (int i = 0; i < args.size(); i++) {
            String token = args.get(i);
            if (token == null || token.isBlank()) {
                continue;
            }
            if (token.startsWith("-")) {
                options.add(token);
                if (OPTIONS_WITH_SEPARATE_VALUE.contains(token) && i + 1 < args.size()) {
                    options.add(args.get(++i));
                }
                continue;
            }
            if ("clean".equals(token)) {
                clean = true;
                continue;
            }
            goals.add(token);
        }
        return new MavenCommandLine(options, goals, clean);
    }

    public List<String> options() {
        return options;
    }

    public List<String> goals() {
        return goals;
    }

    public boolean cleanRequested() {
        return cleanRequested;
    }

    /** True when there is at least one non-clean lifecycle goal to run. */
    public boolean hasBuildGoals() {
        return !goals.isEmpty();
    }

    /** Options plus the original non-clean goals. */
    public List<String> roundArgs() {
        List<String> out = new ArrayList<>(options);
        out.addAll(goals);
        return out;
    }

    /** Options plus the original non-clean goals, excluding overridden properties. */
    public List<String> roundArgsExcluding(String... propertyNames) {
        java.util.Set<String> excluded = java.util.Set.of(propertyNames);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            String token = options.get(i);
            if (isDefinitionOption(token, excluded)) {
                if ((token.equals("-D") || token.equals("--define")) && i + 1 < options.size()) {
                    i++;
                }
                continue;
            }
            out.add(token);
        }
        out.addAll(goals);
        return out;
    }

    private static boolean isDefinitionOption(String token, java.util.Set<String> excluded) {
        String prefix = null;
        if (token.startsWith("-D") && token.length() > 2) {
            prefix = token.substring(2);
        } else if (token.startsWith("--define=")) {
            prefix = token.substring("--define=".length());
        } else if (token.equals("-D") || token.equals("--define")) {
            return true;
        }
        if (prefix == null) {
            return false;
        }
        int eq = prefix.indexOf('=');
        String name = eq < 0 ? prefix : prefix.substring(0, eq);
        return excluded.contains(name);
    }

    /** Options plus only {@code clean}; empty when the outer command did not request clean. */
    public List<String> cleanArgs() {
        if (!cleanRequested) {
            return List.of();
        }
        List<String> out = new ArrayList<>(options);
        out.add("clean");
        return out;
    }

    /**
     * Builds a concrete process command list for the given Maven executable and arguments.
     * On Windows {@code .cmd/.bat} launchers must run through {@code cmd.exe /c}.
     */
    public static List<String> processCommand(Path executable, List<String> args) {
        String exe = executable == null ? "mvn" : executable.toString();
        List<String> command = new ArrayList<>();
        String lower = exe.toLowerCase(Locale.ROOT);
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) {
            command.add("cmd.exe");
            command.add("/d");
            command.add("/c");
            command.add(exe);
        } else {
            command.add(exe);
        }
        command.addAll(args);
        return command;
    }

    /**
     * Resolves the Maven executable for child builds: {@code maven.home} system property first,
     * then {@code MAVEN_HOME}/{@code M2_HOME}, project wrapper, and finally {@code mvn} on PATH.
     */
    public static Path resolveExecutable(Path projectRoot, java.util.function.Function<String, String> env) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String launcher = windows ? "mvn.cmd" : "mvn";
        String mavenHome = System.getProperty("maven.home");
        Path fromProperty = underHome(mavenHome, launcher);
        if (fromProperty != null) {
            return fromProperty;
        }
        Path fromEnv = underHome(env.apply("MAVEN_HOME"), launcher);
        if (fromEnv != null) {
            return fromEnv;
        }
        Path fromM2 = underHome(env.apply("M2_HOME"), launcher);
        if (fromM2 != null) {
            return fromM2;
        }
        if (projectRoot != null) {
            Path wrapper = projectRoot.resolve(windows ? "mvnw.cmd" : "mvnw");
            if (Files.isRegularFile(wrapper)) {
                return wrapper.toAbsolutePath().normalize();
            }
        }
        return Path.of(launcher);
    }

    private static Path underHome(String home, String launcher) {
        if (home == null || home.isBlank()) {
            return null;
        }
        Path candidate = Path.of(home).resolve("bin").resolve(launcher);
        return Files.isRegularFile(candidate) ? candidate.toAbsolutePath().normalize() : null;
    }
}