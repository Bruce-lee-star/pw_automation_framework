package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 字段级差异分类口径：index / email / migration-report / case 共用同一套语义，
 * 且分类只由差异自身决定，不受所属 API 调用的 verdict 覆盖。
 */
class MigrationDiffTaxonomyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("逐类语义：同路径值不同是 Mismatch，缺失/多出字段独立成态")
    void classifiesEachDifferenceCategory() {
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.MISMATCH)).isEqualTo("Mismatch");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.MISMATCH))
                .isEqualTo("Same path, different value");
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.MISSING)).isEqualTo("Missing field");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.MISSING))
                .isEqualTo("Present in baseline, absent in candidate");
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.EXTRA)).isEqualTo("Extra field");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.EXTRA))
                .isEqualTo("Absent in baseline, present in candidate");

        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_MISMATCH", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_MISSING", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISSING);
        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_EXTRA", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.EXTRA);
        assertThat(MigrationDiffTaxonomy.ofDiff("IGNORE", "FIELD_MISMATCH", "IGNORED", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.IGNORED);
    }

    @Test
    @DisplayName("FAIL 调用中的 WARN 易变差异仍归 Dynamic，不被 verdict 覆盖成 Mismatch")
    void warnDiffOnFailedCallRemainsDynamic() {
        assertThat(MigrationDiffTaxonomy.ofDiff("WARN", "VOLATILE_DIFFERENT", "VOLATILE", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.DYNAMIC);
        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "BODY_MISMATCH", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofDiff("WARN", "BODY_MISMATCH", "MISMATCH", true, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofNoDiff("INCONCLUSIVE", true, true, true))
                .isEqualTo(MigrationDiffTaxonomy.INCONCLUSIVE);
        assertThat(MigrationDiffTaxonomy.ofNoDiff("EQUAL", true, true, true))
                .isEqualTo(MigrationDiffTaxonomy.EQUAL);
    }

    @Test
    @DisplayName("breakdown 只统计已知 verdict，逐行给出定义与计数")
    void breakdownBuildsRowsWithDefinitionsAndFailClosed() {
        ObjectNode report = MAPPER.createObjectNode();
        ArrayNode apis = report.putArray("apis");
        ObjectNode api = apis.addObject();
        api.put("verdict", "FAIL");
        api.put("hasBaseline", true).put("hasCandidate", true);
        ArrayNode diffs = api.putArray("diffs");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_MISMATCH").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_MISSING").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_EXTRA").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "WARN").put("type", "VOLATILE_DIFFERENT").put("diffClass", "VOLATILE");
        diffs.addObject().put("level", "IGNORE").put("type", "FIELD_MISMATCH").put("diffClass", "IGNORED");
        ObjectNode unknown = apis.addObject();
        unknown.put("verdict", "UNRECOGNIZED");

        Map<String, Object> breakdown = MigrationDiffTaxonomy.breakdown(report);
        assertThat(breakdown.get("total")).isEqualTo(5);
        assertThat(breakdown.get("mismatch")).isEqualTo(1);
        assertThat(breakdown.get("missing")).isEqualTo(1);
        assertThat(breakdown.get("extra")).isEqualTo(1);
        assertThat(breakdown.get("dynamic")).isEqualTo(1);
        assertThat(breakdown.get("ignored")).isEqualTo(1);
        assertThat(breakdown.get("differences")).isEqualTo(3);

        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> rows = (java.util.List<Map<String, Object>>) breakdown.get("rows");
        assertThat(rows).hasSize(7);
        assertThat(rows.get(1)).containsEntry("label", "Mismatch")
                .containsEntry("count", 1)
                .containsEntry("definition", "Same path, different value");
        assertThat(rows.get(2)).containsEntry("label", "Missing field")
                .containsEntry("definition", "Present in baseline, absent in candidate");
        assertThat(rows.get(3)).containsEntry("label", "Extra field")
                .containsEntry("definition", "Absent in baseline, present in candidate");
    }
}
