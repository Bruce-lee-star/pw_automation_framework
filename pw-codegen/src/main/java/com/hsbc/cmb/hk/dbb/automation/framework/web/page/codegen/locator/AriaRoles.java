package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorRoleVocabulary;

/**
 * ARIA 角色判定的 codegen 侧适配入口：role 字符串 ⇄ Playwright {@code AriaRole} 常量名。
 *
 * <p><b>本类只做薄委托</b>：唯一事实来源是 pw-core 的 {@link LocatorRoleVocabulary}
 * （纯字符串、零 Playwright 依赖）。执行侧 {@code LocatorResolver} 在 pw-web-ui、不能反向依赖
 * codegen，因此两侧必须共享同一份规范，否则 {@code image} / {@code menuitem-checkbox}
 * 会在生成侧映射成功、执行侧解析失败，形成静默漂移。</p>
 *
 * <p>{@link #ariaConstant(String)} 返回 {@code null} 表示不能映射到确切常量，调用方必须回退 CSS；
 * {@link #isLocatable(String)} 排除可映射但按 role 定位没有业务意义（generic/none/presentation）
 * 的角色。词表、别名与归一化全部由 core 持有，本类不缓存、不反射枚举。</p>
 */
public final class AriaRoles {

    private AriaRoles() {
    }

    /** 映射到确切的 Playwright 常量名；{@code null} 表示必须回退 CSS 定位。 */
    public static String ariaConstant(String raw) {
        return LocatorRoleVocabulary.ariaConstant(raw);
    }

    /** 该角色是否值得用角色定位（可映射且不是 generic/none/presentation）。 */
    public static boolean isLocatable(String raw) {
        return LocatorRoleVocabulary.isLocatable(raw);
    }
}
