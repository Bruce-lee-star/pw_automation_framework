package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 迁移产物落盘后，增量刷新同目录的 index / email，使迁移入口卡片与结论摘要出现（设计 §6.5）。
 *
 * <p>时序问题：index/email 在 RunFinished 渲染，此时迁移 CLI 尚未运行、产物不存在；
 * 因此那次渲染探测不到迁移产物。本类在迁移报告写完后，从 per-case JSON（真相源，无损）
 * 重建 outcomes，重新渲染 index/email——此时 {@link MigrationReportLink#from(Path)} 能探测到
 * 刚落盘的产物并注入入口。刷新是尽力而为：失败只告警，绝不影响比对结论与产物本身。</p>
 */
public final class MigrationArtifactRefresh {

    private static final Logger log = LoggerFactory.getLogger(MigrationArtifactRefresh.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MigrationArtifactRefresh() {
    }

    /** 尽力刷新；无 per-case JSON 且无有效迁移指针时静默跳过。 */
    public static void refresh(Path runDir) {
        if (runDir == null || !Files.isDirectory(runDir)) {
            return;
        }
        try {
            List<TestOutcome> outcomes = loadOutcomes(runDir);
            // compare-only 输出根（如 -Dpw.report.output 指向独立对比目录）没有 per-case JSON，
            // 但 latest.json 指针已指向有效对比报告；此时仍须用空 outcomes 渲染 index/email，
            // 否则迁移报告与 index/email 完全脱节。
            if (outcomes.isEmpty()) {
                // 已有且已接线的 index.html 说明这是已发布的 Target 轮报告，不能用空 outcomes 覆盖；
                // 若已有 index.html 但尚未接线（Target 轮同样没有 case 结果），仍要补建入口，
                // 不能仅凭 index 文件存在就跳过。
                if (!MigrationReportLink.from(runDir).containsKey("migrationLink")
                        || hasMigrationEntry(runDir.resolve("index.html"))) {
                    return;
                }
            }
            AggregateBuilder.writeIndex(runDir, outcomes);
            EmailReportRenderer.writeEmailReport(runDir, outcomes);
        } catch (Throwable t) {
            log.warn("migration artifact refresh failed for {}: {}", runDir, t.toString());
        }
    }

    private static boolean hasMigrationEntry(Path index) {
        if (!Files.isRegularFile(index)) {
            return false;
        }
        try {
            return Files.readString(index, java.nio.charset.StandardCharsets.UTF_8)
                    .contains("data-section=\"migration-entry\"");
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 只收 per-case JSON：新布局是 {@code <runDir>/<outcomeId>/<outcomeId>.json}，
     * 旧布局是 {@code <runDir>/<outcomeId>.json}。其它 JSON 即使将来字段兼容也不误收。
     */
    private static List<TestOutcome> loadOutcomes(Path runDir) throws IOException {
        List<TestOutcome> out = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(runDir)) {
            paths.filter(p -> isOutcomeFile(p, runDir))
                    .forEach(p -> {
                        try {
                            TestOutcome o = MAPPER.readValue(p.toFile(), TestOutcome.class);
                            String expectedId = expectedOutcomeId(p, runDir);
                            if (o != null && expectedId.equals(o.getOutcomeId())) {
                                out.add(o);
                            }
                        } catch (Exception ignored) {
                            // 非 outcome 的 json（如其它工具产物）按文件名白名单跳过。
                        }
                    });
        }
        return out;
    }

    private static boolean isOutcomeFile(Path p, Path runDir) {
        if (!Files.isRegularFile(p)) {
            return false;
        }
        // 对比/迁移目录下也可能有 baseline 的 per-case JSON：它们属于另一轮快照，不能混入主报告 outcomes。
        Path relative = runDir.relativize(p);
        if (relative.getNameCount() > 1) {
            String top = relative.getName(0).toString();
            if ("api-compare".equals(top) || "migration".equals(top)) {
                return false;
            }
        }
        String name = p.getFileName().toString();
        if (!name.endsWith(".json")) {
            return false;
        }
        Path parent = p.getParent();
        if (parent == null) {
            return false;
        }
        if (!parent.equals(runDir)) {
            return name.equals(parent.getFileName() + ".json");
        }
        String stem = name.substring(0, name.length() - ".json".length());
        return !stem.isBlank()
                && !stem.startsWith("pw-summary")
                && !stem.startsWith("migration-report")
                && !stem.equals("run")
                && !stem.equals("snapshot")
                && !stem.equals("meta");
    }

    private static String expectedOutcomeId(Path p, Path runDir) {
        Path parent = p.getParent();
        if (parent != null && !parent.equals(runDir)) {
            return parent.getFileName().toString();
        }
        String name = p.getFileName().toString();
        return name.substring(0, name.length() - ".json".length());
    }
}
