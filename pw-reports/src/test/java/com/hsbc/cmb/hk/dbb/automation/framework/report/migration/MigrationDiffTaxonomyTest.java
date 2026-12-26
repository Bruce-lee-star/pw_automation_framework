package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 字段级差异分类口径：index / email / migration-report / case 共用同一套精确值语义。
 * 不存在 Dynamic 或 Incomplete；只有用户显式忽略（IGNORE）才归 Ignored fields。
 */
class MigrationDiffTaxonomyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("四类字段分类配色互不相同（红 / 橙 / 紫 / 灰）")
    void fourCategoriesUseDistinctColors() {
        List<String> colors = MigrationDiffTaxonomy.ORDER.stream()
                .map(MigrationDiffTaxonomy::color).toList();
        assertThat(colors).containsExactly("#dc2626", "#ea580c", "#7c3aed", "#94a3b8")
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("逐类语义：同路径值不同是 Mismatch，缺失/多出字段独立成态，无 Dynamic/Incomplete")
    void classifiesEachDifferenceCategory() {
        assertThat(MigrationDiffTaxonomy.ORDER).containsExactly(
                MigrationDiffTaxonomy.MISMATCH, MigrationDiffTaxonomy.MISSING,
                MigrationDiffTaxonomy.EXTRA, MigrationDiffTaxonomy.IGNORED)
                .doesNotContain(MigrationDiffTaxonomy.EQUAL);
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.MISMATCH)).isEqualTo("Mismatch");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.MISMATCH))
                .isEqualTo("Same path, different value");
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.MISSING)).isEqualTo("Missing field");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.MISSING))
                .isEqualTo("Present in baseline, absent in candidate");
        assertThat(MigrationDiffTaxonomy.label(MigrationDiffTaxonomy.EXTRA)).isEqualTo("Extra field");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.EXTRA))
                .isEqualTo("Absent in baseline, present in candidate");
        assertThat(MigrationDiffTaxonomy.definition(MigrationDiffTaxonomy.IGNORED))
                .isEqualTo("Excluded from comparison by user policy");

        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_MISMATCH", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_MISSING", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISSING);
        assertThat(MigrationDiffTaxonomy.ofDiff("ERROR", "FIELD_EXTRA", "MISMATCH", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.EXTRA);
        assertThat(MigrationDiffTaxonomy.ofDiff("IGNORE", "FIELD_MISMATCH", "IGNORED", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.IGNORED);
        // 没有 Dynamic 中间态：任何非用户忽略的值差异都是精确 Mismatch
        assertThat(MigrationDiffTaxonomy.ofDiff("WARN", "VOLATILE_DIFFERENT", "VOLATILE", false, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofDiff("WARN", "BODY_MISMATCH", "MISMATCH", true, "FAIL"))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofNoDiff("FAIL", true, true, true))
                .isEqualTo(MigrationDiffTaxonomy.MISMATCH);
        assertThat(MigrationDiffTaxonomy.ofNoDiff("EQUAL", true, true, true))
                .isEqualTo(MigrationDiffTaxonomy.EQUAL);
    }

    @Test
    @DisplayName("breakdown 按精确值汇总：只列用户策略忽略字段名，未知 verdict 判 FAIL")
    void breakdownBuildsRowsAndIgnoredFieldPathsFailClosed() {
        ObjectNode report = MAPPER.createObjectNode();
        ArrayNode apis = report.putArray("apis");
        ObjectNode api = apis.addObject();
        api.put("verdict", "FAIL");
        api.put("hasBaseline", true).put("hasCandidate", true);
        ArrayNode diffs = api.putArray("diffs");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_MISMATCH").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_MISSING").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "ERROR").put("type", "FIELD_EXTRA").put("diffClass", "MISMATCH");
        diffs.addObject().put("level", "WARN").put("type", "VOLATILE_DIFFERENT").put("diffClass", "VOLATILE")
                .put("path", "response.headers.date").put("policySource", "GLOBAL");
        diffs.addObject().put("level", "IGNORE").put("type", "FIELD_MISMATCH")
                .put("diffClass", "IGNORED").put("path", "response.body.nonce").put("policySource", "CODE");
        ObjectNode unknown = apis.addObject();
        unknown.put("verdict", "UNRECOGNIZED");
        unknown.putArray("diffs");

        Map<String, Object> breakdown = MigrationDiffTaxonomy.breakdown(report);
        assertThat(breakdown.get("total")).isEqualTo(5);
        assertThat(breakdown.get("mismatch")).isEqualTo(2);
        assertThat(breakdown.get("missing")).isEqualTo(1);
        assertThat(breakdown.get("extra")).isEqualTo(1);
        assertThat(breakdown.get("ignored")).isEqualTo(1);
        assertThat(breakdown.get("differences")).isEqualTo(4);
        assertThat(breakdown).doesNotContainKey("match");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) breakdown.get("rows");
        assertThat(rows).hasSize(4).extracting(r -> r.get("label"))
                .containsExactly("Mismatch", "Missing field", "Extra field", "Ignored fields");
        assertThat(rows.get(0)).containsEntry("label", "Mismatch")
                .containsEntry("count", 2);
        assertThat(rows.get(3)).containsEntry("label", "Ignored fields")
                .containsEntry("count", 1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ignoredFields = (List<Map<String, Object>>) breakdown.get("ignoredFields");
        assertThat(ignoredFields).containsExactly(
                Map.of("path", "response.body.nonce", "source", "CODE"));
    }
}
