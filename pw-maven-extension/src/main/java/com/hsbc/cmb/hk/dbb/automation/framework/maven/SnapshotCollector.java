package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.ComparePlan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Discovers and aggregates per-module migration snapshots produced by one child round.
 *
 * <p>Layout produced by {@code MigrationEvidenceSink}:
 * {@code <roundReportRoot>/migration/<moduleKey>/<runId>/<role>/snapshot.json}.</p>
 */
final class SnapshotCollector {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SnapshotCollector() {
    }

    /**
     * Finds all usable snapshot directories for every module under one round report root.
     * Multiple run directories for the same module are kept because parallel forks of one module
     * produce separate runIds and must all contribute evidence to the same round.
     */
    static Map<String, List<Path>> discoverRoundAll(Path roundReportRoot, String expectedRole, String expectedUri) {
        Path migrationRoot = roundReportRoot.resolve("migration");
        if (!Files.isDirectory(migrationRoot)) {
            return Map.of();
        }
        Map<String, List<Candidate>> byModule = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(migrationRoot, 8)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(f -> "snapshot.json".equals(f.getFileName().toString())).toList()) {
                Path roleDir = file.getParent();
                if (roleDir == null || roleDir.getParent() == null) {
                    continue;
                }
                boolean usable = "BASELINE".equals(expectedRole)
                        ? ComparePlan.isUsableBaselineSnapshot(roleDir, expectedUri)
                        : ComparePlan.isUsableTargetSnapshot(roleDir, expectedUri);
                if (!usable) {
                    continue;
                }
                String moduleKey = moduleKeyOf(migrationRoot, roleDir);
                long modified = lastModified(roleDir.resolve("snapshot.json"));
                byModule.computeIfAbsent(moduleKey, key -> new ArrayList<>())
                        .add(new Candidate(roleDir.toAbsolutePath().normalize(), modified));
            }
        } catch (IOException ignored) {
            // Best-effort discovery; no valid snapshot will be reported as unavailable.
        }
        Map<String, List<Path>> result = new TreeMap<>();
        for (Map.Entry<String, List<Candidate>> entry : byModule.entrySet()) {
            List<Path> dirs = new ArrayList<>();
            entry.getValue().stream()
                    .sorted((a, b) -> {
                        int cmp = Long.compare(b.modified(), a.modified());
                        return cmp != 0 ? cmp : a.dir().toString().compareTo(b.dir().toString());
                    })
                    .forEach(candidate -> dirs.add(candidate.dir()));
            result.put(entry.getKey(), List.copyOf(dirs));
        }
        return result;
    }

    /** Newest usable snapshot directory per module (historical baseline reuse). */
    static Map<String, Path> discoverRound(Path roundReportRoot, String expectedRole, String expectedUri) {
        Map<String, Path> result = new TreeMap<>();
        for (Map.Entry<String, List<Path>> entry : discoverRoundAll(roundReportRoot, expectedRole, expectedUri).entrySet()) {
            if (!entry.getValue().isEmpty()) {
                result.put(entry.getKey(), entry.getValue().get(0));
            }
        }
        return result;
    }

    /** Wraps one snapshot per module into the multi-fork shape used by {@link #aggregate}. */
    static Map<String, List<Path>> asModuleLists(Map<String, Path> onePerModule) {
        Map<String, List<Path>> result = new TreeMap<>();
        onePerModule.forEach((key, dir) -> result.put(key, List.of(dir)));
        return result;
    }

    /**
     * Finds historical baseline snapshots from an earlier published comparison or legacy migration
     * layout. Only usable snapshots matching the current baseline host are returned.
     */
    static Map<String, Path> discoverHistoricalBaseline(Path reportRoot, String expectedUri) {
        if (reportRoot == null) {
            return Map.of();
        }
        Path normalized = reportRoot.toAbsolutePath().normalize();
        Map<String, List<Path>> byModule = new TreeMap<>();
        for (String sub : List.of("api-compare", "migration")) {
            Path base = normalized.resolve(sub);
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(base, 10)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(f -> "snapshot.json".equals(f.getFileName().toString())).toList()) {
                    Path roleDir = file.getParent();
                    if (roleDir == null || !"baseline".equalsIgnoreCase(roleDir.getFileName().toString())) {
                        continue;
                    }
                    if (!ComparePlan.isUsableBaselineSnapshot(roleDir, expectedUri)) {
                        continue;
                    }
                    String module = moduleKeyOfHistorical(base, roleDir);
                    byModule.computeIfAbsent(module, k -> new ArrayList<>()).add(roleDir.toAbsolutePath().normalize());
                }
            } catch (IOException ignored) {
                // Best-effort historical lookup.
            }
        }
        Map<String, Path> newest = new TreeMap<>();
        for (Map.Entry<String, List<Path>> entry : byModule.entrySet()) {
            Path best = entry.getValue().stream()
                    .max((a, b) -> {
                        int cmp = Long.compare(lastModified(a.resolve("snapshot.json")),
                                lastModified(b.resolve("snapshot.json")));
                        return cmp != 0 ? cmp : a.toString().compareTo(b.toString());
                    })
                    .orElse(null);
            if (best != null) {
                newest.put(entry.getKey(), best);
            }
        }
        return newest;
    }

    /**
     * Produces a single snapshot directory consumable by {@code MigrationComparator}. A single
     * module snapshot is used in place; multiple modules are merged into {@code aggregateDir}
     * with module-prefixed case keys so endpoints from different modules never collide.
     */
    static Path aggregate(Map<String, List<Path>> modules, Path aggregateDir, String expectedRole,
                          String expectedUri) throws IOException {
        if (modules == null || modules.isEmpty()) {
            return null;
        }
        int total = 0;
        Path single = null;
        for (List<Path> dirs : modules.values()) {
            if (dirs != null) {
                total += dirs.size();
                if (dirs.size() == 1) {
                    single = dirs.get(0);
                }
            }
        }
        if (total == 0) {
            return null;
        }
        if (total == 1) {
            return single;
        }
        Files.createDirectories(aggregateDir);
        boolean multi = modules.size() > 1;
        ArrayNode mergedRecords = MAPPER.createArrayNode();
        ArrayNode mergedCases = MAPPER.createArrayNode();
        long captureErrors = 0;
        String firstRunId = "";
        String startedAt = "";
        String finishedAt = "";
        int runs = 0;
        for (Map.Entry<String, List<Path>> entry : modules.entrySet()) {
            String moduleKey = entry.getKey();
            List<Path> dirs = entry.getValue();
            if (dirs == null) {
                continue;
            }
            for (Path dir : dirs) {
                runs++;
                JsonNode records = readArray(dir.resolve("snapshot.json"));
                for (JsonNode record : records) {
                    if (record.isObject()) {
                        mergedRecords.add(prefixRecord((ObjectNode) record.deepCopy(), moduleKey, multi));
                    }
                }
                copyDirectory(dir.resolve("bodies"), aggregateDir.resolve("bodies"));
                JsonNode meta = readObject(dir.resolve("meta.json"));
                JsonNode runDoc = readObject(dir.resolve("run.json"));
                long dirCaptureErrors = 0;
                if (meta != null) {
                    dirCaptureErrors = Math.max(dirCaptureErrors, meta.path("captureError").asLong(0));
                }
                if (runDoc != null) {
                    dirCaptureErrors = Math.max(dirCaptureErrors,
                            runDoc.path("run").path("captureError").asLong(0));
                }
                captureErrors += dirCaptureErrors;
                if (runDoc != null) {
                    JsonNode run = runDoc.path("run");
                    if (firstRunId.isEmpty()) {
                        firstRunId = run.path("runId").asText("");
                        startedAt = run.path("startedAt").asText("");
                        finishedAt = run.path("finishedAt").asText("");
                    }
                    JsonNode cases = runDoc.path("cases");
                    if (cases.isArray()) {
                        for (JsonNode c : cases) {
                            if (c.isObject()) {
                                mergedCases.add(prefixRunCase((ObjectNode) c.deepCopy(), moduleKey, multi));
                            }
                        }
                    }
                }
            }
        }
        writeJson(aggregateDir.resolve("snapshot.json"), mergedRecords);
        ObjectNode meta = MAPPER.createObjectNode();
        meta.put("schemaVersion", "3.0");
        meta.put("role", expectedRole);
        meta.put("snapshotComplete", true);
        meta.put("captureError", captureErrors);
        meta.put("aggregatedModules", modules.size());
        meta.put("aggregatedRuns", runs);
        writeJson(aggregateDir.resolve("meta.json"), meta);
        ObjectNode runDoc = MAPPER.createObjectNode();
        runDoc.put("schemaVersion", "3.0");
        ObjectNode run = runDoc.putObject("run");
        run.put("runId", firstRunId.isEmpty() ? "aggregated" : firstRunId + "-aggregated");
        run.put("role", expectedRole);
        run.put("host", expectedUri);
        run.put("startedAt", startedAt);
        run.put("finishedAt", finishedAt);
        run.put("records", mergedRecords.size());
        run.put("captureError", captureErrors);
        run.put("snapshotComplete", true);
        runDoc.set("cases", mergedCases);
        writeJson(aggregateDir.resolve("run.json"), runDoc);
        return aggregateDir;
    }

    
    private static ObjectNode prefixRecord(ObjectNode record, String moduleKey, boolean multi) {
        if (!multi || moduleKey == null || moduleKey.isBlank() || "root".equals(moduleKey)) {
            return record;
        }
        record.put("module", moduleKey);
        prefixText(record, "caseId", moduleKey);
        prefixText(record, "logicalCaseKey", moduleKey);
        return record;
    }

    private static ObjectNode prefixRunCase(ObjectNode c, String moduleKey, boolean multi) {
        if (!multi || moduleKey == null || moduleKey.isBlank() || "root".equals(moduleKey)) {
            return c;
        }
        c.put("module", moduleKey);
        prefixText(c, "caseId", moduleKey);
        prefixText(c, "logicalCaseKey", moduleKey);
        return c;
    }

    private static void prefixText(ObjectNode node, String field, String moduleKey) {
        if (node.has(field) && !node.path(field).asText("").isBlank()) {
            node.put(field, moduleKey + "::" + node.path(field).asText());
        }
    }

    private static JsonNode readArray(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return MAPPER.createArrayNode();
        }
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        return node != null && node.isArray() ? node : MAPPER.createArrayNode();
    }

    private static JsonNode readObject(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        return node != null && node.isObject() ? node : null;
    }

    private static void writeJson(Path file, JsonNode node) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                StandardCharsets.UTF_8);
    }

    private static String moduleKeyOf(Path migrationRoot, Path roleDir) {
        Path relative = migrationRoot.relativize(roleDir);
        // Legacy layout: migration/<runId>/<role> -> root module.
        if (relative.getNameCount() <= 2) {
            return "root";
        }
        return relative.getName(0).toString();
    }

    private static String moduleKeyOfHistorical(Path base, Path roleDir) {
        Path relative = base.relativize(roleDir);
        for (int i = 0; i < relative.getNameCount(); i++) {
            if ("snapshots".equals(relative.getName(i).toString()) && i + 1 < relative.getNameCount()) {
                return relative.getName(i + 1).toString();
            }
        }
        if ("migration".equals(base.getFileName().toString()) && relative.getNameCount() >= 3) {
            return relative.getName(0).toString();
        }
        return "root";
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return Long.MIN_VALUE;
        }
    }

    static void copyDirectory(Path source, Path target) throws IOException {
        if (source == null || !Files.isDirectory(source)) {
            return;
        }
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path src : walk.toList()) {
                Path dst = target.resolve(source.relativize(src).toString());
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Path parent = dst.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    record Candidate(Path dir, long modified) {
    }
}