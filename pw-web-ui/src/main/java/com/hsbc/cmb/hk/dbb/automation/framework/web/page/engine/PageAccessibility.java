package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.hsbc.cmb.hk.dbb.automation.framework.web.codegen.spi.RoleCodegenBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.assertions.PageAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaSnapshotMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

/**
 * 可访问性操作工厂（WEB-P1-2 Phase 4）：从 {@link BasePage} 下沉 {@code dumpAccessibilityRoles}。
 *
 * <p>与 {@link LocatorFactory}/{@link CookieManager}/{@link PageFrameShadow}/{@link PageViewport}
 * 同源模式。经 codegen SPI 桥接 dump 角色（classpath 无 framework-codegen 时降级跳过），
 * 日志路由回 {@code BasePage.class}。
 *
 * <p>本类方法为 framework-internal。
 */
public final class PageAccessibility {

    private static final Logger log = LoggerFactory.getLogger(BasePage.class);

    private PageAccessibility() {
    }

    /**
     * 打印当前页面中可交互元素的 {@code role = name}，
     * 便于据此编写 {@code @RoleElement(role = ..., key = ...)} 注解。
     * 用法：临时在测试里调用 {@code loginPage.dumpAccessibilityRoles();}，
     * 查看控制台输出后，把每行 {@code role = name} 抄进注解即可。
     * <p>注意：基于注入脚本遍历 DOM 的 computedRole/computedName（兼容无 Playwright
     * accessibilitySnapshot API 的版本），仅覆盖主 frame；iframe 内元素请对对应 frame 调用。
     */
    public static void dumpAccessibilityRoles(BasePage bp) {
        bp.ensurePageValid();
        // 经 codegen 桥接：codegen 模块在 classpath 时复刻原 a11y dump 行为；
        // 不在时降级跳过（codegen 已成为可选模块，见架构整改计划 T2-2）。
        RoleCodegenBridgeRegistry.getBridge().ifPresentOrElse(
                b -> b.dumpAccessibilityRoles(bp.getPage()),
                () -> log.warn(
                        "[a11y] framework-codegen module not loaded, skipping accessibility role dump"));
    }

    /**
     * 采集 AI 模式的页面 aria snapshot：包含 {@code [ref=e2]} 元素引用与 iframe 子树，
     * 与 Playwright 1.64+ 的 {@code Page.getByRef(ref)} 配套使用。
     *
     * <p>返回纯文本，不暴露 Playwright 快照对象。
     */
    public static String aiAriaSnapshot(BasePage bp) {
        requirePage(bp);
        return bp.getPage().ariaSnapshot(new Page.AriaSnapshotOptions().setMode(AriaSnapshotMode.AI));
    }

    /** 断言整页 aria snapshot 与期望 YAML 相符，超时沿用元素等待配置。 */
    public static void assertMatchesAriaSnapshot(BasePage bp, String expectedYaml) {
        int timeoutSec = Math.max(1, (int) Math.ceil(PlaywrightManager.config().getElementCheckTimeout() / 1000.0));
        assertMatchesAriaSnapshot(bp, expectedYaml, timeoutSec);
    }

    /** 断言整页 aria snapshot 与期望 YAML 相符（显式超时秒）。 */
    public static void assertMatchesAriaSnapshot(BasePage bp, String expectedYaml, int timeoutSec) {
        requirePage(bp);
        if (expectedYaml == null || expectedYaml.isBlank()) {
            throw new IllegalArgumentException("expectedYaml must not be null or blank");
        }
        if (timeoutSec <= 0) {
            throw new IllegalArgumentException("timeoutSec must be > 0");
        }
        bp.ensurePageValid();
        PlaywrightAssertions.assertThat(bp.getPage()).matchesAriaSnapshot(expectedYaml,
                new PageAssertions.MatchesAriaSnapshotOptions()
                        .setTimeout(TimeUnit.SECONDS.toMillis(timeoutSec)));
    }

    private static void requirePage(BasePage bp) {
        if (bp == null) {
            throw new IllegalArgumentException("BasePage must not be null for accessibility operations");
        }
    }
}
