package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import org.junit.After;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 迁移配置访问器契约（设计文档 §5.1 / §5.2）。
 *
 * <p><b>本类钉住的核心回归</b>：{@code -Dapi.migration.enabled=true} 必须生效。若有人把访问器改回
 * {@code ApiFrameworkConfig}（读 {@code ConfigFactory.parseFile} 快照、不认系统属性），
 * 这个用例立刻变红——否则 CI 两轮都不采集、比对器拿到空快照、流水线照样绿（假绿）。</p>
 *
 * <p>复位纪律：每个用例前后都清掉自己设的系统属性，避免污染同 JVM 的其他用例。</p>
 */
public class MigrationConfigTest {

    private static final String[] KEYS = {
            "api.migration.enabled", "api.migration.mode", "api.migration.run-id", "api.migration.role",
            "api.migration.array.order.sensitive", "api.migration.body.mode",
            "api.migration.body.max.bytes", "api.migration.preview.bytes",
            "api.migration.flush.records", "api.migration.volatile.fields",
            "api.migration.volatile.json.paths", "api.migration.cookie.compare",
            "api.migration.failure.on.missing", "api.migration.key.mode",
            "api.migration.compare.node.budget"
    };

    @After
    public void clearProperties() {
        for (String key : KEYS) {
            System.clearProperty(key);
        }
    }

    @Test
    public void enabledFalseByDefault() {
        assertFalse("默认必须关闭：关闭时采集路径零开销", MigrationConfig.enabled());
    }

    @Test
    public void systemPropertyEnablesCollection() {
        System.setProperty("api.migration.enabled", "true");
        assertTrue("系统属性层必须压过配置文件默认值（防 ApiFrameworkConfig 假绿回归）",
                MigrationConfig.enabled());
    }

    @Test
    public void booleanParsingIsFailClosed() {
        System.setProperty("api.migration.enabled", "yes");
        assertTrue(MigrationConfig.enabled());
        System.setProperty("api.migration.enabled", "1");
        assertTrue(MigrationConfig.enabled());
        System.setProperty("api.migration.enabled", "maybe");
        assertFalse("非 true/yes/1 一律按关闭处理", MigrationConfig.enabled());
    }

    @Test
    public void enumsFallBackOnUnknownValue() {
        System.setProperty("api.migration.mode", "enforce");
        assertEquals(MigrationConfig.Mode.ENFORCE, MigrationConfig.mode());
        System.setProperty("api.migration.mode", "nonsense");
        assertEquals("非法枚举值必须回落默认，不得抛异常中断采集",
                MigrationConfig.Mode.COMPARE, MigrationConfig.mode());
        System.setProperty("api.migration.body.mode", "inline");
        assertEquals(MigrationConfig.BodyMode.INLINE, MigrationConfig.bodyMode());
        System.setProperty("api.migration.key.mode", "api_only");
        assertEquals(MigrationConfig.KeyMode.API_ONLY, MigrationConfig.keyMode());
        System.setProperty("api.migration.cookie.compare", "none");
        assertEquals(MigrationConfig.CookieCompare.NONE, MigrationConfig.cookieCompare());
    }

    @Test
    public void listsSplitAndTrim() {
        System.setProperty("api.migration.volatile.fields", " Date , x-custom-id ,, ");
        List<String> fields = MigrationConfig.volatileFields();
        assertTrue("内置默认项必须被覆盖为配置值", fields.contains("Date"));
        assertTrue(fields.contains("x-custom-id"));
        assertFalse("空元素必须被丢弃", fields.contains(""));
    }

    @Test
    public void numericValuesFallBackWhenUnparsable() {
        System.setProperty("api.migration.preview.bytes", "not-a-number");
        assertEquals(256, MigrationConfig.previewBytes());
        System.setProperty("api.migration.flush.records", "0");
        assertEquals("非正值必须回落到默认 200，避免除零/不落盘", 200, MigrationConfig.flushRecords());
        System.setProperty("api.migration.body.max.bytes", "1048576");
        assertEquals(1_048_576, MigrationConfig.bodyMaxBytes());
    }
}