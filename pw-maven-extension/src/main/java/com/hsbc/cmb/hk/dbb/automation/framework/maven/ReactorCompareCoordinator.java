package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.MigrationArtifactRefresh;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.MigrationReportLink;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Reactor-level API migration comparison orchestrator.
 *
 * <p>Runs at most one clean, then serial Baseline/Target child builds in isolated report roots,
 * aggregates snapshots per module, invokes the existing comparator/report engine, publishes the
 * Target report plus comparison entry under the final report root, and returns a process exit code
 * that the Maven extension propagates to fail the outer build on execution/test failure or a
 * blocking comparison verdict ({@code FAIL} / {@code INCONCLUSIVE}).</p>
 */
public final class ReactorCompareCoordinator {

    public static final String ENV_PHASE = "PW_API_COMPARE_PHASE";
    public static final String ENV_FULL_HOST_URL = "FULL_HOST_URL";
    public static final String ENV_REPORT_OUTPUT = "PW_REPORT_OUTPUT";
    public static final String PROP_REPORT_OUTPUT = "pw.report.output";
    public static final String PROP_REACTOR_ROOT = "pw.internal.reactor.root";
    public static final int EXIT_EXECUTION_FAILED = 2;
    /** 两轮测试均成功，但 API 契约比对结论为 FAIL / INCONCLUSIVE（fail-closed 门禁）。 */
    public static final int EXIT_COMPARE_FAILED = 3;

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RoundRunner runner;

    public ReactorCompareCoordinator(RoundRunner runner) {
        this.runner = runner;
    }

    /** Child Maven processes carry the injected phase env; the extension must not recurse. */
    public static boolean isChildRound(Map<String, String> env) {
        String phase = env == null ? null : env.get(ENV_PHASE);
        return phase != null && !phase.isBlank();
    }

    public int coordinate(ReactorContext context) throws IOException, InterruptedException {
        String target;
        String baseline;
        try {
            target = ApiCompareConfig.normalizeBaseUri(context.targetBaseUri());
            baseline = ApiCompareConfig.normalizeBaseUri(context.baselineBaseUri());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid API compare base URI: " + e.getMessage(), e);
        }
        MavenCommandLine maven = MavenCommandLine.parse(context.mavenArgs());
        if (!maven.hasBuildGoals()) {
            log("no test lifecycle goal in original command; comparison skipped");
            return 0;
        }
        boolean sameHost = ApiCompareConfig.sameBaseUri(baseline, target);
        Path finalReportRoot = context.finalReportRoot().toAbsolutePath().normalize();
        Path reactorRoot = context.root().toAbsolutePath().normalize();
        if (reactorRoot.startsWith(finalReportRoot)) {
            // 发布阶段会清理报告根下的历史产物；指向工程根或祖先会删除源码与模块目录。
            throw new IllegalArgumentException(
                    "configured report output must not contain the Maven reactor root");
        }
        if (finalReportRoot.startsWith(reactorRoot) && !isUnderTargetDirectory(reactorRoot, finalReportRoot)) {
            // 发布清理会清空报告根；Reactor 内只允许 target 下的构建产物目录，避免误删 src/docs 等源码目录。
            throw new IllegalArgumentException(
                    "configured report output inside the Maven reactor root must be under a target directory");
        }
        if (Files.isRegularFile(finalReportRoot.resolve("pom.xml"))) {
            // 报告根直接指向子模块/工程目录时，发布清理会删掉 pom.xml 与源码。
            throw new IllegalArgumentException(
                    "configured report output must not point to a Maven project directory");
        }
        Path cleanLog = null;
        Path workspace = null;
        String comparisonId;
        Path comparisonDir;
        Path logsDir;
        try {
            if (maven.cleanRequested() && !sameHost) {
                cleanLog = Files.createTempFile("pw-api-compare-clean-", ".log");
                Map<String, String> cleanEnv = new LinkedHashMap<>(context.environment());
                cleanEnv.put(ENV_PHASE, "CLEAN");
                RoundInvocation clean = new RoundInvocation("clean",
                        MavenCommandLine.processCommand(context.mavenExecutable(), maven.cleanArgs()),
                        context.root(), cleanEnv, cleanLog);
                int cleanExit = runner.run(clean);
                if (cleanExit != 0) {
                    writeErrorPointer(finalReportRoot, null, baseline, target,
                            "clean step failed with exit code " + cleanExit);
                    return cleanExit;
                }
            }

            comparisonId = nextComparisonId(finalReportRoot.resolve("api-compare"));
            workspace = Files.createDirectories(
                    context.root().resolve("target").resolve("pw-compare").resolve(comparisonId));
            comparisonDir = finalReportRoot.resolve("api-compare").resolve(comparisonId);
            logsDir = comparisonDir.resolve("logs");
            Files.createDirectories(logsDir);
            if (cleanLog != null && Files.isRegularFile(cleanLog)) {
                Files.copy(cleanLog, logsDir.resolve("clean.log"), StandardCopyOption.REPLACE_EXISTING);
            }

            Map<String, List<Path>> baselineSnapshots;
            int baselineExit = 0;
            if (sameHost) {
                Map<String, Path> historical = SnapshotCollector.discoverHistoricalBaseline(finalReportRoot, baseline);
                baselineSnapshots = SnapshotCollector.asModuleLists(historical);
                if (baselineSnapshots.isEmpty()) {
                    writeErrorPointer(finalReportRoot, comparisonId, baseline, target,
                            "Baseline and Target base URI are identical and no usable historical baseline "
                                    + "snapshot exists under the configured report root");
                    return EXIT_EXECUTION_FAILED;
                }
                log("same-host upgrade: reusing " + baselineSnapshots.size()
                        + " historical baseline module snapshot(s)");
            } else {
                Path baselineReports = workspace.resolve("baseline-reports");
                baselineExit = runRound("baseline", "BASELINE", baselineReports, baseline,
                        context, maven, logsDir.resolve("baseline.log"));
                baselineSnapshots = SnapshotCollector.discoverRoundAll(baselineReports, "BASELINE", baseline);
                if (baselineSnapshots.isEmpty()) {
                    SnapshotCollector.copyDirectory(baselineReports.resolve("migration"),
                            comparisonDir.resolve("baseline").resolve("snapshots"));
                    SnapshotCollector.copyDirectory(baselineReports,
                            comparisonDir.resolve("baseline").resolve("reports"));
                    writeErrorPointer(finalReportRoot, comparisonId, baseline, target,
                            "Baseline round produced no usable snapshot (exit=" + baselineExit + ")");
                    return baselineExit != 0 ? baselineExit : EXIT_EXECUTION_FAILED;
                }
            }

            Path targetReports = workspace.resolve("target-reports");
            int targetExit = runRound("target", "TARGET", targetReports, target,
                    context, maven, logsDir.resolve("target.log"));
            Map<String, List<Path>> targetSnapshots =
                    SnapshotCollector.discoverRoundAll(targetReports, "CANDIDATE", target);

            Path baselineAggregate = SnapshotCollector.aggregate(baselineSnapshots,
                    workspace.resolve("aggregate").resolve("baseline"), "BASELINE", baseline);
            Path targetAggregate = SnapshotCollector.aggregate(targetSnapshots,
                    workspace.resolve("aggregate").resolve("target"), "CANDIDATE", target);

            // Archive snapshots/reports before publishing or clearing workspaces.
            if (sameHost && baselineAggregate != null) {
                archiveBaselineSnapshots(baselineSnapshots, comparisonDir.resolve("baseline").resolve("snapshots"));
            } else {
                SnapshotCollector.copyDirectory(workspace.resolve("baseline-reports").resolve("migration"),
                        comparisonDir.resolve("baseline").resolve("snapshots"));
                SnapshotCollector.copyDirectory(workspace.resolve("baseline-reports"),
                        comparisonDir.resolve("baseline").resolve("reports"));
            }
            SnapshotCollector.copyDirectory(targetReports.resolve("migration"),
                    comparisonDir.resolve("target").resolve("snapshots"));
            SnapshotCollector.copyDirectory(targetReports,
                    comparisonDir.resolve("target").resolve("reports"));
            publishTargetReports(targetReports, finalReportRoot, workspace);

            if (targetSnapshots.isEmpty() || targetAggregate == null) {
                writeErrorPointer(finalReportRoot, comparisonId, baseline, target,
                        "Target round produced no usable snapshot (exit=" + targetExit + ")");
                return targetExit != 0 ? targetExit : EXIT_EXECUTION_FAILED;
            }
            if (baselineAggregate == null) {
                writeErrorPointer(finalReportRoot, comparisonId, baseline, target,
                        "Baseline snapshots unavailable for comparison");
                return baselineExit != 0 ? baselineExit : EXIT_EXECUTION_FAILED;
            }

            MigrationComparator.Result compared = new MigrationComparator()
                    .compare(baselineAggregate, targetAggregate, comparisonDir, finalReportRoot, sameHost);
            writeLatestPointer(finalReportRoot, comparisonId, baseline, target, compared,
                    compared.htmlPath(), compared.jsonPath());
            MigrationArtifactRefresh.refresh(finalReportRoot);
            writeManifest(comparisonDir, comparisonId, baseline, target, baselineExit, targetExit,
                    baselineSnapshots, targetSnapshots, compared);
            log("comparison " + comparisonId + " verdict=" + compared.verdict());

            if (targetExit != 0) {
                return targetExit;
            }
            if (baselineExit != 0) {
                return baselineExit;
            }
            int gateExit = verdictExitCode(compared.verdict());
            if (gateExit != 0) {
                log("comparison verdict " + compared.verdict() + " blocks the build (exit=" + gateExit + ")");
            }
            return gateExit;
        } finally {
            // Temp clean log and workspace are internal scratch; remove on success, failure and
            // exceptions alike (including failures between workspace creation and the main phase).
            // Archives live under api-compare, never under workspace.
            if (cleanLog != null) {
                try {
                    Files.deleteIfExists(cleanLog);
                } catch (IOException ignored) {
                    // Best-effort cleanup only; comparison outcome must not be masked.
                }
            }
            if (workspace != null) {
                deleteWorkspaceQuietly(workspace);
            }
        }
    }

    /** 对比结论门禁（无 mode 开关，固定 fail-closed）：仅 EQUAL / PASS_WITH_WARN 放行。 */
    static int verdictExitCode(MigrationComparator.Verdict verdict) {
        return verdict == MigrationComparator.Verdict.EQUAL
                || verdict == MigrationComparator.Verdict.PASS_WITH_WARN ? 0 : EXIT_COMPARE_FAILED;
    }

    private int runRound(String label, String phase, Path reportRoot, String baseUri,
                         ReactorContext context, MavenCommandLine maven, Path logFile)
            throws IOException, InterruptedException {
        Map<String, String> env = new LinkedHashMap<>(context.environment());
        env.put(ENV_PHASE, phase);
        env.put(ENV_FULL_HOST_URL, baseUri);
        env.put(ENV_REPORT_OUTPUT, reportRoot.toString());
        List<String> args = new java.util.ArrayList<>(maven.roundArgsExcluding(
                PROP_REPORT_OUTPUT, ENV_FULL_HOST_URL, PROP_REACTOR_ROOT));
        args.add("-D" + PROP_REPORT_OUTPUT + "=" + reportRoot);
        args.add("-D" + ENV_FULL_HOST_URL + "=" + baseUri);
        args.add("-D" + PROP_REACTOR_ROOT + "=" + context.root().toAbsolutePath().normalize());
        RoundInvocation invocation = new RoundInvocation(label,
                MavenCommandLine.processCommand(context.mavenExecutable(), args),
                context.root(), env, logFile);
        Files.createDirectories(logFile.getParent());
        if (!Files.exists(logFile)) {
            Files.writeString(logFile, "", StandardCharsets.UTF_8);
        }
        return runner.run(invocation);
    }

    private void archiveBaselineSnapshots(Map<String, List<Path>> baselineSnapshots, Path destination)
            throws IOException {
        for (Map.Entry<String, List<Path>> entry : baselineSnapshots.entrySet()) {
            for (Path source : entry.getValue()) {
                String runName = source.getParent() == null ? "historical" : source.getParent().getFileName().toString();
                Path target = destination.resolve(entry.getKey()).resolve(runName).resolve("baseline");
                SnapshotCollector.copyDirectory(source, target);
            }
        }
    }

    private static void publishTargetReports(Path targetReports, Path finalReportRoot, Path workspace)
            throws IOException {
        Files.createDirectories(finalReportRoot);
        if (!Files.isDirectory(targetReports)) {
            return;
        }
        Path safeWorkspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
        try (Stream<Path> children = Files.list(finalReportRoot)) {
            for (Path child : children.toList()) {
                if ("api-compare".equals(child.getFileName().toString())) {
                    continue;
                }
                // 报告根与工作区重叠时，删除祖先目录会连带删掉尚未发布的 target-reports。
                Path normalized = child.toAbsolutePath().normalize();
                if (safeWorkspace != null && safeWorkspace.startsWith(normalized)) {
                    continue;
                }
                deleteRecursively(child);
            }
        }
        try (Stream<Path> children = Files.list(targetReports)) {
            for (Path child : children.toList()) {
                String name = child.getFileName().toString();
                if ("migration".equals(name) || "api-compare".equals(name)) {
                    continue;
                }
                Path dest = finalReportRoot.resolve(name);
                if (Files.isDirectory(child)) {
                    SnapshotCollector.copyDirectory(child, dest);
                } else {
                    Files.copy(child, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static boolean isUnderTargetDirectory(Path reactorRoot, Path finalReportRoot) {
        Path relative;
        try {
            relative = reactorRoot.relativize(finalReportRoot);
        } catch (IllegalArgumentException e) {
            return false;
        }
        for (Path segment : relative) {
            if ("target".equals(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    private static void writeLatestPointer(Path reportRoot, String comparisonId, String baseline, String target,
                                           MigrationComparator.Result compared, Path html, Path json)
            throws IOException {
        ObjectNode pointer = MAPPER.createObjectNode();
        pointer.put("status", "OK");
        pointer.put("comparisonId", comparisonId);
        pointer.put("reportHtml", posix(reportRoot.relativize(html)));
        pointer.put("reportJson", posix(reportRoot.relativize(json)));
        String verdict = compared.verdict().name();
        pointer.put("verdict", verdict);
        ObjectNode summary = compared.report().path("summary").isObject()
                ? ((ObjectNode) compared.report().path("summary")).deepCopy()
                : MAPPER.createObjectNode();
        pointer.set("summary", summary);
        JsonNode evidenceRuns = compared.report().path("evidence").path("runs");
        ObjectNode base = pointer.putObject("baseline");
        base.put("baseUri", baseline);
        base.put("runId", evidenceRuns.path("baseline").path("runId").asText(""));
        base.put("rerunCases", summary.path("baselineRerunCases").asInt(0));
        base.put("snapshotComplete", evidenceRuns.path("baseline").path("snapshotComplete").asBoolean(false));
        ObjectNode tgt = pointer.putObject("target");
        tgt.put("baseUri", target);
        tgt.put("runId", evidenceRuns.path("candidate").path("runId").asText(""));
        tgt.put("rerunCases", summary.path("targetRerunCases").asInt(0));
        tgt.put("snapshotComplete", evidenceRuns.path("candidate").path("snapshotComplete").asBoolean(false));
        pointer.put("generatedAt", compared.report().path("generatedAt").asText(""));
        writePointerFile(reportRoot, pointer);
    }

    private static void writeErrorPointer(Path reportRoot, String comparisonId, String baseline, String target,
                                          String error) {
        try {
            Files.createDirectories(reportRoot);
            String effectiveId = comparisonId == null || comparisonId.isBlank()
                    ? "error-" + STAMP.format(Instant.now()) + "-" + ProcessHandle.current().pid()
                    : comparisonId;
            Path errorDir = reportRoot.resolve("api-compare").resolve(effectiveId);
            Files.createDirectories(errorDir);
            Path errorHtml = errorDir.resolve("migration-report.html");
            Files.writeString(errorHtml, "<!doctype html><html lang=\"en\"><head><meta charset=\"UTF-8\">"
                    + "<title>API Compare Error</title></head><body>"
                    + "<h1>API Migration Comparison Failed</h1>"
                    + "<p>" + escapeHtml(error) + "</p>"
                    + "<p>Baseline: " + escapeHtml(baseline) + "<br>Target: " + escapeHtml(target) + "</p>"
                    + "</body></html>", StandardCharsets.UTF_8);
            ObjectNode pointer = MAPPER.createObjectNode();
            pointer.put("status", "ERROR");
            pointer.put("comparisonId", effectiveId);
            pointer.put("reportHtml", posix(reportRoot.relativize(errorHtml)));
            pointer.put("reportJson", "");
            pointer.put("verdict", "INCONCLUSIVE");
            pointer.put("error", error);
            ObjectNode summary = pointer.putObject("summary");
            summary.put("verdict", "INCONCLUSIVE");
            summary.put("totalApis", 0);
            summary.put("withError", 0);
            summary.put("withWarnOnly", 0);
            summary.put("inconclusive", 0);
            ObjectNode base = pointer.putObject("baseline");
            base.put("baseUri", baseline);
            ObjectNode tgt = pointer.putObject("target");
            tgt.put("baseUri", target);
            writePointerFile(reportRoot, pointer);
            MigrationArtifactRefresh.refresh(reportRoot);
        } catch (IOException e) {
            log("failed to write error pointer: " + e.getMessage());
        }
    }

    private static String escapeHtml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static void writePointerFile(Path reportRoot, ObjectNode pointer) throws IOException {
        Path pointerFile = reportRoot.resolve(MigrationReportLink.POINTER_FILE);
        Files.createDirectories(pointerFile.getParent());
        Path tmp = pointerFile.resolveSibling("latest.json.tmp");
        Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(pointer),
                StandardCharsets.UTF_8);
        Files.move(tmp, pointerFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeManifest(Path comparisonDir, String comparisonId, String baseline, String target,
                                      int baselineExit, int targetExit, Map<String, List<Path>> baselineSnapshots,
                                      Map<String, List<Path>> targetSnapshots, MigrationComparator.Result compared)
            throws IOException {
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("comparisonId", comparisonId);
        manifest.put("generatedAt", Instant.now().toString());
        manifest.put("baselineBaseUri", baseline);
        manifest.put("targetBaseUri", target);
        manifest.put("baselineExitCode", baselineExit);
        manifest.put("targetExitCode", targetExit);
        manifest.put("verdict", compared.verdict().name());
        ObjectNode modules = manifest.putObject("modules");
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        names.addAll(baselineSnapshots.keySet());
        names.addAll(targetSnapshots.keySet());
        for (String name : names) {
            ObjectNode m = modules.putObject(name);
            m.put("baseline", baselineSnapshots.containsKey(name));
            m.put("target", targetSnapshots.containsKey(name));
        }
        Files.writeString(comparisonDir.resolve("compare-manifest.json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest), StandardCharsets.UTF_8);
    }

    private static String nextComparisonId(Path compareRoot) {
        String base = STAMP.format(Instant.now()) + "-" + ProcessHandle.current().pid();
        String candidate = base;
        int seq = 1;
        while (Files.exists(compareRoot.resolve(candidate))) {
            candidate = base + "-" + (++seq);
        }
        return candidate;
    }

    private static String posix(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static void deleteWorkspaceQuietly(Path workspace) {
        try {
            deleteRecursively(workspace);
        } catch (IOException ignored) {
            // Workspace cleanup is best effort; artifacts are archived under api-compare.
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (Stream<Path> walk = Files.walk(path)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        } else {
            Files.deleteIfExists(path);
        }
    }

    private static void log(String message) {
        System.out.println("[pw-api-compare] " + message);
    }
}