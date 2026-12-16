package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code api.migration.ignore.paths} 的匹配语义：精确 / 前缀 / 叶子 / 通配。
 *
 * <p>这里只测匹配器本身，不碰配置层：{@link MigrationIgnorePaths} 是纯函数，
 * 配置读取与比对接线在 {@code MigrationComparatorTest} 里覆盖。</p>
 */
class MigrationIgnorePathsTest {

    @Test
    @DisplayName("未配置时一律不忽略")
    void emptyNeverMatches() {
        assertThat(MigrationIgnorePaths.empty().matches("response.headers.date")).isFalse();
        assertThat(MigrationIgnorePaths.empty().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("精确路径与大小写无关")
    void exactPath() {
        MigrationIgnorePaths ignore = MigrationIgnorePaths.fromConfig();
        // fromConfig 读默认空值，这里直接用反射之外的入口构造同一语义：走系统属性
        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "Response.Headers.Date");
        try {
            MigrationIgnorePaths configured = MigrationIgnorePaths.fromConfig();
            assertThat(configured.matches("response.headers.date")).isTrue();
            assertThat(configured.matches("response.headers.datex")).isFalse();
        } finally {
            restore(previous);
        }
        assertThat(ignore.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("前缀匹配：配置 response.body 命中其下所有字段")
    void prefixPath() {
        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "response.body");
        try {
            MigrationIgnorePaths ignore = MigrationIgnorePaths.fromConfig();
            assertThat(ignore.matches("response.body")).isTrue();
            assertThat(ignore.matches("response.body.amount")).isTrue();
            assertThat(ignore.matches("response.bodyitems")).isFalse();
        } finally {
            restore(previous);
        }
    }

    @Test
    @DisplayName("不带点的模式按叶子名匹配：date 命中任意层级的 date")
    void leafPath() {
        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "date");
        try {
            MigrationIgnorePaths ignore = MigrationIgnorePaths.fromConfig();
            assertThat(ignore.matches("response.headers.date")).isTrue();
            assertThat(ignore.matches("request.headers.date")).isTrue();
            assertThat(ignore.matches("response.headers.content-type")).isFalse();
        } finally {
            restore(previous);
        }
    }

    @Test
    @DisplayName("通配按段展开：items[*].amount 只命中该层字段")
    void globPath() {
        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "response.body.items[*].amount");
        try {
            MigrationIgnorePaths ignore = MigrationIgnorePaths.fromConfig();
            assertThat(ignore.matches("response.body.items[0].amount")).isTrue();
            assertThat(ignore.matches("response.body.items[12].amount")).isTrue();
            assertThat(ignore.matches("response.body.items[0].ccy")).isFalse();
        } finally {
            restore(previous);
        }
    }

    @Test
    @DisplayName("空项与空白项被丢弃，不影响其它模式")
    void blankItemsAreDropped() {
        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", " , response.headers.date , ");
        try {
            MigrationIgnorePaths ignore = MigrationIgnorePaths.fromConfig();
            assertThat(ignore.patterns()).containsExactly("response.headers.date");
            assertThat(ignore.matches("response.headers.date")).isTrue();
        } finally {
            restore(previous);
        }
    }

    private static void restore(String previous) {
        if (previous == null) {
            System.clearProperty("api.migration.ignore.paths");
        } else {
            System.setProperty("api.migration.ignore.paths", previous);
        }
    }
}