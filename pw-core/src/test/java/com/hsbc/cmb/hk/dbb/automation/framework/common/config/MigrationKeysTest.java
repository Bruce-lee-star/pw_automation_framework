package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import org.junit.After;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 迁移键的读取契约（设计文档 §5.2）：<b>必须经注册表 + {@link ConfigReader} 读系统属性</b>。
 *
 * <p>若有人改成 {@code ApiFrameworkConfig}（读 {@code ConfigFactory.parseFile} 快照、不合并 JVM 属性），
 * {@code -Dapi.migration.enabled=true} 会静默失效——两轮都不采集、比对器拿到空快照、流水线照样绿。
 * 本用例就是那道回归闸门。</p>
 *
 * <p>同时钉住注册表新增的类型化读取：{@code booleanValue / intValue / listValue / enumValue}
 * 的回落口径（非法值一律回落默认，不抛异常）。</p>
 */
public class MigrationKeysTest {

    @After
    public void clearProperties() {
        for (ConfigRegistry key : ConfigRegistry.all()) {
            if (key.key().startsWith("api.migration.")) {
                System.clearProperty(key.key());
            }
        }
    }

    @Test
    public void collectionIsOffByDefault() {
        assertFalse("默认必须关闭：关闭时采集路径零开销",
                ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
    }

    @Test
    public void systemPropertyReachesTheSwitch() {
        System.setProperty("api.migration.enabled", "true");
        assertTrue("系统属性层必须生效（防 parseFile 快照造成的假绿回归）",
                ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
        System.setProperty("api.migration.enabled", "yes");
        assertTrue(ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
        System.setProperty("api.migration.enabled", "1");
        assertTrue(ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
        System.setProperty("api.migration.enabled", "maybe");
        assertFalse("非 true/yes/1 一律 fail-closed", ConfigRegistry.API_MIGRATION_ENABLED.booleanValue());
    }

    @Test
    public void stringValueTrimsAndFallsBack() {
        assertEquals("AUTO", ConfigRegistry.API_MIGRATION_ROLE.stringValue());
        System.setProperty("api.migration.role", "  BASELINE  ");
        assertEquals("BASELINE", ConfigRegistry.API_MIGRATION_ROLE.stringValue());
        System.setProperty("api.migration.role", "   ");
        assertEquals("空白串必须回落默认值", "AUTO", ConfigRegistry.API_MIGRATION_ROLE.stringValue());
    }

    @Test
    public void intValueFallsBackOnGarbage() {
        assertEquals(256, ConfigRegistry.API_MIGRATION_PREVIEW_BYTES.intValue());
        System.setProperty("api.migration.preview.bytes", "1024");
        assertEquals(1024, ConfigRegistry.API_MIGRATION_PREVIEW_BYTES.intValue());
        System.setProperty("api.migration.preview.bytes", "not-a-number");
        assertEquals("不可解析时必须回落注册表默认值", 256,
                ConfigRegistry.API_MIGRATION_PREVIEW_BYTES.intValue());
        assertEquals("0 是合法值（0 = 不限），注册表不做业务裁剪", 0,
                ConfigRegistry.API_MIGRATION_BODY_MAX_BYTES.intValue());
    }

    @Test
    public void listValueSplitsTrimsAndDropsEmpties() {
        List<String> defaults = ConfigRegistry.API_MIGRATION_VOLATILE_FIELDS.listValue();
        assertTrue("未配置时给注册表默认项", defaults.contains("date"));
        System.setProperty("api.migration.volatile.fields", " Date , x-custom-id ,, ");
        List<String> configured = ConfigRegistry.API_MIGRATION_VOLATILE_FIELDS.listValue();
        assertEquals("配置值整体覆盖默认项", List.of("Date", "x-custom-id"), configured);
    }

    @Test
    public void enumValueIsCaseInsensitiveAndFailSafe() {
        assertEquals(MigrationTestMode.COMPARE,
                ConfigRegistry.API_MIGRATION_MODE.enumValue(MigrationTestMode.class, MigrationTestMode.COMPARE));
        System.setProperty("api.migration.mode", "enforce");
        assertEquals(MigrationTestMode.ENFORCE,
                ConfigRegistry.API_MIGRATION_MODE.enumValue(MigrationTestMode.class, MigrationTestMode.COMPARE));
        System.setProperty("api.migration.mode", "nonsense");
        assertEquals("非法枚举值回落 fallback，不中断采集",
                MigrationTestMode.COMPARE,
                ConfigRegistry.API_MIGRATION_MODE.enumValue(MigrationTestMode.class, MigrationTestMode.COMPARE));
        System.setProperty("api.migration.mode", "api-only");
        assertEquals("连字符按枚举常量下划线匹配", MigrationTestMode.API_ONLY,
                ConfigRegistry.API_MIGRATION_MODE.enumValue(MigrationTestMode.class, MigrationTestMode.COMPARE));
    }

    /** 与 {@code MigrationComparator.Mode} 同形的测试枚举：注册表解析逻辑与具体枚举无关。 */
    private enum MigrationTestMode { COMPARE, ENFORCE, API_ONLY }
}