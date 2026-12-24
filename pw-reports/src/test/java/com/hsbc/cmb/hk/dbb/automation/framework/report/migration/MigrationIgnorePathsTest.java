package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 迁移比对忽略路径的匹配语义：精确 / 前缀 / 叶子 / 通配。
 *
 * <p>忽略路径只能来自代码内策略（{@code ApiComparisonPolicy.ignorePaths()}），
 * 不读取任何全局内部配置；这里只验证纯匹配器。</p>
 */
class MigrationIgnorePathsTest {

    @Test
    @DisplayName("空集合一律不忽略")
    void emptyNeverMatches() {
        assertThat(MigrationIgnorePaths.empty().matches("response.headers.date")).isFalse();
        assertThat(MigrationIgnorePaths.empty().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("精确路径与大小写无关")
    void exactPath() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromPatterns(List.of("Response.Headers.Date"));
        assertThat(ignore.matches("response.headers.date")).isTrue();
        assertThat(ignore.matches("response.headers.datex")).isFalse();
    }

    @Test
    @DisplayName("前缀匹配：response.body 命中其下所有字段")
    void prefixPath() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromPatterns(List.of("response.body"));
        assertThat(ignore.matches("response.body")).isTrue();
        assertThat(ignore.matches("response.body.amount")).isTrue();
        assertThat(ignore.matches("response.bodyitems")).isFalse();
    }

    @Test
    @DisplayName("不带点的模式按叶子名匹配：date 命中任意层级的 date")
    void leafPath() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromPatterns(List.of("date"));
        assertThat(ignore.matches("response.headers.date")).isTrue();
        assertThat(ignore.matches("request.headers.date")).isTrue();
        assertThat(ignore.matches("response.headers.content-type")).isFalse();
    }

    @Test
    @DisplayName("通配按段展开：items[*].amount 只命中该层字段")
    void globPath() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromPatterns(
                List.of("response.body.items[*].amount"));
        assertThat(ignore.matches("response.body.items[0].amount")).isTrue();
        assertThat(ignore.matches("response.body.items[12].amount")).isTrue();
        assertThat(ignore.matches("response.body.items[0].ccy")).isFalse();
    }

    @Test
    @DisplayName("空项与空白项被丢弃，不影响其它模式")
    void blankItemsAreDropped() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromPatterns(
                List.of(" ", "response.headers.date", ""));
        assertThat(ignore.patterns()).containsExactly("response.headers.date");
        assertThat(ignore.matches("response.headers.date")).isTrue();
    }
}