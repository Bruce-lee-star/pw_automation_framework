package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Maven Reactor 扩展的极简文件配置层契约。 */
class ReactorFileConfigResolverTest {

    @TempDir
    Path root;

    @Test
    @DisplayName("HOCON/flat 配置中的 http(s) URL 不得被 // 注释规则截断，且行首 // 注释仍生效")
    void urlValueWithDoubleSlashIsNotTruncated() throws IOException {
        Path conf = root.resolve("pw.conf");
        Files.writeString(conf, "api.compare.target.base-uri = http://new.example.com:8080/api\n"
                + "// comment line\n"
                + "api.base.uri.default = https://legacy.example.com\n", StandardCharsets.UTF_8);
        String previous = System.getProperty("pw.config.file");
        System.setProperty("pw.config.file", conf.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://new.example.com:8080/api");
            assertThat(resolver.resolve("api.base.uri.default"))
                    .isEqualTo("https://legacy.example.com");
            assertThat(resolver.resolve("// comment line")).isNull();
        } finally {
            if (previous == null) {
                System.clearProperty("pw.config.file");
            } else {
                System.setProperty("pw.config.file", previous);
            }
        }
    }
}
