package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.e2e;

import com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.PwReportPlugin;
import io.cucumber.junit.Cucumber;
import io.cucumber.junit.CucumberOptions;
import org.junit.runner.RunWith;

/** 真实 Cucumber 运行入口：只注册框架插件，不注册任何业务身份钩子。 */
@RunWith(Cucumber.class)
@CucumberOptions(
        features = "classpath:features/framework-identity.feature",
        glue = "com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.e2e",
        plugin = "com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.PwReportPlugin",
        tags = "not @ignored")
public final class CucumberIdentityRunner {

    static {
        // 让编译器保留插件类引用；Cucumber 自身按类名反射实例化。
        if (PwReportPlugin.class == null) {
            throw new IllegalStateException("unreachable");
        }
    }

    private CucumberIdentityRunner() {
    }
}
