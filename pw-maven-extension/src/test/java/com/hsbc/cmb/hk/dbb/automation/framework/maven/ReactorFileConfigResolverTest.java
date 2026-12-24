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
    @DisplayName("显式 pw.config.file 优先级必须高于工程目录默认配置文件")
    void explicitConfigFileOverridesProjectConfig() throws IOException {
        Path project = root.resolve("project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://project.example.com\n", StandardCharsets.UTF_8);
        Path explicit = root.resolve("explicit.conf");
        Files.writeString(explicit,
                "api.compare.target.base-uri = http://explicit.example.com\n", StandardCharsets.UTF_8);

        String previousUserDir = System.getProperty("user.dir");
        String previousConfigFile = System.getProperty("pw.config.file");
        System.setProperty("user.dir", project.toString());
        System.setProperty("pw.config.file", explicit.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://explicit.example.com");
        } finally {
            if (previousUserDir == null) {
                System.clearProperty("user.dir");
            } else {
                System.setProperty("user.dir", previousUserDir);
            }
            if (previousConfigFile == null) {
                System.clearProperty("pw.config.file");
            } else {
                System.setProperty("pw.config.file", previousConfigFile);
            }
        }
    }

    @Test
    @DisplayName("行尾单独的 # 也必须被识别为注释")
    void trailingHashAtEndOfLineIsStillAComment() throws IOException {
        Path conf = root.resolve("trailing.conf");
        Files.writeString(conf, "api.compare.target.base-uri = http://new.example.com #\n",
                StandardCharsets.UTF_8);
        String previous = System.getProperty("pw.config.file");
        System.setProperty("pw.config.file", conf.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://new.example.com");
        } finally {
            if (previous == null) {
                System.clearProperty("pw.config.file");
            } else {
                System.setProperty("pw.config.file", previous);
            }
        }
    }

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
