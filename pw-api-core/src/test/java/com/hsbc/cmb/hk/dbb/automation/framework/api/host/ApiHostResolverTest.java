package com.hsbc.cmb.hk.dbb.automation.framework.api.host;

import com.hsbc.cmb.hk.dbb.automation.framework.api.core.entity.Entity;
import com.hsbc.cmb.hk.dbb.automation.framework.api.domain.enums.APIResources;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * base URI 解析契约（评审 C-1 的回归口）。
 *
 * <p>钉住三件事：① {@code FULL_HOST_URL} 三态（未设 / 有值 / 空白串）；② 空白串必须按未设置处理
 * （上游只判 null/empty，空白串会被当成 Host 用）；③ <b>两条构造路径同值</b>——
 * {@code new Entity().getBaseUri()}、{@code APIResources.BASE_URI} 与解析器本身必须一致，
 * 否则裸 {@code new Entity()} 会静默丢掉 Host 覆盖。</p>
 */
public class ApiHostResolverTest {

    private static final String OVERRIDE = "https://migration.example.com";

    @After
    public void clearOverride() {
        System.clearProperty("FULL_HOST_URL");
    }

    @Test
    public void overrideTakesPrecedence() {
        System.setProperty("FULL_HOST_URL", OVERRIDE);
        assertEquals(OVERRIDE, ApiHostResolver.currentBaseUri());
        assertTrue(ApiHostResolver.overridePresent());
    }

    @Test
    public void overrideIsTrimmed() {
        System.setProperty("FULL_HOST_URL", "  " + OVERRIDE + "  ");
        assertEquals("尾随空格不得进入 URL", OVERRIDE, ApiHostResolver.currentBaseUri());
    }

    @Test
    public void blankOverrideIsTreatedAsUnset() {
        System.setProperty("FULL_HOST_URL", "   ");
        assertFalse("空白串不算有效覆盖", ApiHostResolver.overridePresent());
        String resolved = ApiHostResolver.currentBaseUri();
        assertFalse("空白串不得被当成 Host 返回", resolved.isBlank());
        assertEquals("应回落到 api.base.uri.default", APIResources.BASE_URI.toString(), resolved);
    }

    @Test
    public void bothConstructionPathsAgree() {
        System.setProperty("FULL_HOST_URL", OVERRIDE);
        String fromEntity = new Entity().getBaseUri();
        String fromEnum = APIResources.BASE_URI.toString();
        assertEquals("Entity() 无参构造与 APIResources 必须同源（修 C-1）", OVERRIDE, fromEntity);
        assertEquals(fromEntity, fromEnum);
    }

    @Test
    public void withoutOverrideBothPathsAgreeOnConfiguredDefault() {
        String fromEntity = new Entity().getBaseUri();
        assertEquals(fromEntity, APIResources.BASE_URI.toString());
        assertFalse("未配置也不应返回 null", fromEntity == null);
    }
}