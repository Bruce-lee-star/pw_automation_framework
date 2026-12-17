package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * index / email 对迁移产物的「同目录探测 + 结论读取」统一入口（设计 §6.5）。
 *
 * <p>迁移报告由独立管线生成（双快照比对，非一次 run 的 outcome），但三个产物落在同一 run 目录，
 * 因此总览页与邮件只需按相对文件名探测即可。无产物时返回空 map，模板条件渲染让页面零变化。</p>
 */
public final class MigrationReportLink {

    public static final String HTML_FILE = "migration-report.html";
    public static final String JSON_FILE = "migration-report.json";

    private static final Logger log = LoggerFactory.getLogger(MigrationReportLink.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MigrationReportLink() {
    }

    /**
     * 探测 {@code dir} 下的迁移产物，返回可直接并入 FreeMarker model 的键值。
     * 无 html / json 不可读时返回空或部分字段，调用方按 {@code ?has_content} 条件渲染。
     */
    public static Map<String, Object> from(Path dir) {
        Map<String, Object> model = new LinkedHashMap<>();
        if (dir == null || !Files.isRegularFile(dir.resolve(HTML_FILE))) {
            return model;
        }
        model.put("migrationLink", HTML_FILE);
        Path json = dir.resolve(JSON_FILE);
        if (!Files.isRegularFile(json)) {
            return model;
        }
        try {
            JsonNode summary = MAPPER.readTree(json.toFile()).path("summary");
            String verdict = summary.path("verdict").asText("");
            if (!verdict.isEmpty()) {
                int blocking = summary.path("withError").asInt(0);
                int total = summary.path("totalApis").asInt(0);
                model.put("migrationVerdict", verdict);
                model.put("migrationBlocking", blocking);
                model.put("migrationTotal", total);
                model.put("migrationSummary", verdict + " (" + blocking + " blocking)");
            }
        } catch (IOException | RuntimeException e) {
            log.warn("migration report summary unreadable: {}", json, e);
        }
        return model;
    }
}
