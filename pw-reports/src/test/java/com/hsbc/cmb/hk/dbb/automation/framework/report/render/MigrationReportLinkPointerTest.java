package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** index / email 迁移摘要入口：latest.json 指针优先，旧根目录布局兼容。 */
class MigrationReportLinkPointerTest {

    @TempDir
    Path root;

    @Test
    @DisplayName("latest.json 指针优先：解析版本化报告路径、摘要、主机与 rerun 统计")
    void pointerTakesPriority() throws IOException {
        Path report = root.resolve("api-compare/cid-1/migration-report.html");
        Files.createDirectories(report.getParent());
        Files.writeString(report, "<html></html>", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("api-compare/latest.json"), """
                {
                  "comparisonId": "cid-1",
                  "reportHtml": "api-compare/cid-1/migration-report.html",
                  "reportJson": "api-compare/cid-1/migration-report.json",
                  "verdict": "FAIL",
                  "summary": {
                    "verdict": "FAIL",
                    "totalApis": 12,
                    "withError": 2,
                    "hardFailures": 2
                  },
                  "baseline": {
                    "baseUri": "http://legacy.example.com",
                    "runId": "cid-1-baseline",
                    "rerunCases": 1,
                    "snapshotComplete": true
                  },
                  "target": {
                    "baseUri": "http://new.example.com",
                    "runId": "cid-1-target",
                    "rerunCases": 2,
                    "snapshotComplete": true
                  },
                  "generatedAt": "2026-12-23T00:00:00Z"
                }
                """, StandardCharsets.UTF_8);

        Map<String, Object> model = MigrationReportLink.from(root);

        assertThat(model.get("migrationLink"))
                .isEqualTo("api-compare/cid-1/migration-report.html");
        assertThat(model.get("migrationVerdict")).isEqualTo("FAIL");
        assertThat(model.get("migrationVerdictLabel")).isEqualTo("Mismatch");
        assertThat(model.get("migrationSummary")).isEqualTo("Mismatch (2 mismatched calls)");
        assertThat(model.get("migrationDetailedSummary"))
                .isEqualTo("Mismatch · 12 API calls · 2 mismatched calls · 2 hard failures");
        assertThat(model.get("migrationTotal")).isEqualTo(12);
        assertThat(model.get("migrationHardFailures")).isEqualTo(2);
        assertThat(model.get("migrationBaselineHost")).isEqualTo("http://legacy.example.com");
        assertThat(model.get("migrationTargetHost")).isEqualTo("http://new.example.com");
        assertThat(model.get("migrationBaselineRerunCases")).isEqualTo(1);
        assertThat(model.get("migrationTargetRerunCases")).isEqualTo(2);
    }

    @Test
    @DisplayName("指针 summary 缺 blockedApis 时回退报告 JSON，email 与 index 同源")
    void pointerSummaryFallsBackToReportJsonForBlockedCount() throws IOException {
        Path report = root.resolve("api-compare/cid-2/migration-report.html");
        Files.createDirectories(report.getParent());
        Files.writeString(report, "<html></html>", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("api-compare/cid-2/migration-report.json"), """
                {"summary":{"verdict":"BLOCKED","totalApis":3,"withError":0,
                 "hardFailures":0,"blockedApis":2},"apis":[]}
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("api-compare/latest.json"), """
                {
                  "comparisonId": "cid-2",
                  "reportHtml": "api-compare/cid-2/migration-report.html",
                  "reportJson": "api-compare/cid-2/migration-report.json",
                  "summary": {"verdict": "BLOCKED", "totalApis": 3, "withError": 0, "hardFailures": 0}
                }
                """, StandardCharsets.UTF_8);

        Map<String, Object> model = MigrationReportLink.from(root);

        assertThat(model.get("migrationBlockedApis")).isEqualTo(2);
        assertThat(model.get("migrationDetailedSummary").toString())
                .contains("2 blocked (status expectation check failed)");
    }

    @Test
    @DisplayName("指针指向文件缺失时回退旧根目录 migration-report.html")
    void brokenPointerFallsBackToLegacyLayout() throws IOException {
        Files.writeString(root.resolve("migration-report.html"), "<html></html>",
                StandardCharsets.UTF_8);
        Files.writeString(root.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"EQUAL\",\"totalApis\":3,\"withError\":0}}",
                StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("api-compare"));
        Files.writeString(root.resolve("api-compare/latest.json"),
                "{\"reportHtml\":\"api-compare/missing/migration-report.html\"}",
                StandardCharsets.UTF_8);

        Map<String, Object> model = MigrationReportLink.from(root);

        assertThat(model.get("migrationLink")).isEqualTo("migration-report.html");
        assertThat(model.get("migrationVerdict")).isEqualTo("EQUAL");
        assertThat(model.get("migrationTotal")).isEqualTo(3);
    }

    @Test
    @DisplayName("指针报告路径越界时拒绝，不得把报告目录外文件当迁移入口")
    void pointerPathEscapeIsRejected() throws IOException {
        Path outside = root.getParent().resolve("outside-migration-report.html");
        Files.writeString(outside, "<html>outside</html>", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("api-compare"));
        Files.writeString(root.resolve("api-compare/latest.json"),
                "{\"reportHtml\":\"../outside-migration-report.html\"}",
                StandardCharsets.UTF_8);
        try {
            Map<String, Object> model = MigrationReportLink.from(root);
            assertThat(model).doesNotContainKey("migrationLink");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    @DisplayName("错误指针在 index/email 卡片上展示真实错误原因，而非静默 0 APIs")
    void errorPointerSurfacesErrorReason() throws IOException {
        Path errorHtml = root.resolve("api-compare/err-1/migration-report.html");
        Files.createDirectories(errorHtml.getParent());
        Files.writeString(errorHtml, "<html>error</html>", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("api-compare/latest.json"), """
                {
                  "status": "ERROR",
                  "reportHtml": "api-compare/err-1/migration-report.html",
                  "reportJson": "",
                  "verdict": "FAIL",
                  "error": "Baseline round produced no usable snapshot",
                  "summary": {"verdict": "FAIL", "totalApis": 0, "withError": 0}
                }
                """, StandardCharsets.UTF_8);

        Map<String, Object> model = MigrationReportLink.from(root);

        assertThat(model.get("migrationDetailedSummary").toString())
                .contains("Baseline round produced no usable snapshot");
    }
}