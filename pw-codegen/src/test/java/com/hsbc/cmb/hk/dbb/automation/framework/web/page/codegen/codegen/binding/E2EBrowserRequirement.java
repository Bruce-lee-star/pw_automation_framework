package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap.PlaywrightInitializer;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import org.junit.Assume;

/**
 * 真实浏览器 E2E 的前置检查：本地可跳过，CI 不可跳过。
 *
 * <p>此前两个 E2E 测试都用 {@code Assume} 在浏览器不可用时放弃。后果是 CI 可以全绿但真机零覆盖，
 * 等于没有回归门禁——"全绿"只说明这台机器没装浏览器。这里加一个显式开关
 * {@code -Dpw.e2e.required=true}：CI job 设置它，缺浏览器就直接失败；本地开发不设置，仍可跳过。</p>
 *
 * <p>用显式系统属性而不是自动检测 CI 环境变量：不同 CI 的环境变量各不相同，自动猜会让
 * "在本机跑一次"和"在 CI 跑"行为不一致，且无法在出错时说清该改哪个开关。</p>
 */
final class E2EBrowserRequirement {

    static final String REQUIRED_PROPERTY = "pw.e2e.required";

    private E2EBrowserRequirement() {
    }

    /** 浏览器不可用时：必需模式直接失败（附原因），否则 Assume 跳过。 */
    static void requireOrSkip(BrowserType.LaunchOptions options) {
        Playwright playwright = null;
        try {
            // 统一入口：裸 Playwright.create() 会同步跑 cli.js install，无外网时卡满 10 分钟才失败
            playwright = PlaywrightInitializer.createPlaywrightWithoutBrowserInstall();
            Browser browser = playwright.chromium().launch(options);
            browser.close();
        } catch (RuntimeException e) {
            String reason = "本地 Chrome/Edge 不可用，真实浏览器 E2E 无法执行（"
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + "）";
            if (Boolean.getBoolean(REQUIRED_PROPERTY)) {
                throw new IllegalStateException(reason
                        + "。CI 必须设置 -D" + REQUIRED_PROPERTY + "=false 才允许跳过，"
                        + "或安装浏览器后重跑", e);
            }
            Assume.assumeNoException(reason + "；本地开发可用 -D" + REQUIRED_PROPERTY + "=true 强制失败", e);
        } finally {
            if (playwright != null) {
                playwright.close();
            }
        }
    }
}
