package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import freemarker.template.Configuration;
import freemarker.template.Template;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 顶栏 CI 徽标门禁：index / feature / per-case 共用 {@code macros.ftl#ciBadge}，
 * 有构建号时必须统一显示 {@code Build number: #<n>}。
 */
class CiBadgeRenderTest {

    @Test
    @DisplayName("有 BUILD_NUMBER：显示 Build number: #123，不再显示 job 名")
    void showsBuildNumberInsteadOfJobName() throws Exception {
        Map<String, Object> ci = new LinkedHashMap<>();
        ci.put("ciName", "Jenkins");
        ci.put("job", "folder/job");
        ci.put("number", "123");
        ci.put("commitShort", "abc1234");
        ci.put("url", "https://jenkins.example/job/folder/job/123/");

        String html = renderBadge(ci);

        assertThat(html)
                .contains("Build number: #123")
                .contains("abc1234")
                .doesNotContain("folder/job");
    }

    @Test
    @DisplayName("无 BUILD_NUMBER：回退显示 job 名，不伪造构建号")
    void fallsBackToJobWhenNumberMissing() throws Exception {
        Map<String, Object> ci = new LinkedHashMap<>();
        ci.put("ciName", "Jenkins");
        ci.put("job", "folder/job");

        String html = renderBadge(ci);

        assertThat(html)
                .contains("folder/job")
                .doesNotContain("Build number:");
    }

    private static String renderBadge(Map<String, Object> ci) throws Exception {
        Configuration cfg = new Configuration(Configuration.VERSION_2_3_0);
        cfg.setClassLoaderForTemplateLoading(CiBadgeRenderTest.class.getClassLoader(), "templates");
        cfg.setDefaultEncoding("UTF-8");
        Template template = new Template("probe.ftl",
                "<#import \"macros.ftl\" as m/><@m.ciBadge ci/>", cfg);
        StringWriter out = new StringWriter();
        template.process(Map.of("ci", ci), out);
        return out.toString();
    }
}
