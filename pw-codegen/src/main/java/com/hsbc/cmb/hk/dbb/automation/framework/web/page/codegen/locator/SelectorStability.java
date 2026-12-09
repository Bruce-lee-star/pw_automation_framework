package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator;

import java.util.List;

/**
 * codegen 兼容门面：稳定性判定实现已上移到 pw-core，供执行侧候选诊断与 codegen 共用。
 *
 * <p>保留本类是为了不打断既有 codegen 调用方与测试；新代码可直接使用
 * {@link com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability}。</p>
 */
public final class SelectorStability {

    private SelectorStability() {
    }

    public static boolean isVolatile(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.isVolatile(value);
    }

    public static boolean isStable(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.isStable(value);
    }

    public static List<String> stableTokens(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.stableTokens(value);
    }

    public static String stablePrefix(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.stablePrefix(value);
    }

    public static String stableSuffix(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.stableSuffix(value);
    }

    public static List<String> stableClassNames(String className) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.stableClassNames(className);
    }

    public static String stripCssModuleHash(String token) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.stripCssModuleHash(token);
    }

    public static String maskGeneratedHash(String value) {
        return com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SelectorStability.maskGeneratedHash(value);
    }
}
