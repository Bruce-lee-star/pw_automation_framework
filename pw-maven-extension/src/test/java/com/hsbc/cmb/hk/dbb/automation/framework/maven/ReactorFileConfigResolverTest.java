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
    @DisplayName("扩展层不引入 pw.config.file 引导入口，只读工程目录默认配置")
    void extensionDoesNotReadExplicitConfigFileProperty() throws IOException {
        Path project = Files.createDirectories(root.resolve("project"));
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://project.example.com\n", StandardCharsets.UTF_8);
        Path other = root.resolve("other.conf");
        Files.writeString(other,
                "api.compare.target.base-uri = http://other.example.com\n", StandardCharsets.UTF_8);

        String previousUserDir = System.getProperty("user.dir");
        String previousConfigFile = System.getProperty("pw.config.file");
        System.setProperty("user.dir", project.toString());
        System.setProperty("pw.config.file", other.toString());
        try {
            assertThat(new ReactorFileConfigResolver().resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://project.example.com");
        } finally {
            restore("user.dir", previousUserDir);
            restore("pw.config.file", previousConfigFile);
        }
    }

    @Test
    @DisplayName("resources 是低层默认，工程根 pw.conf 覆盖同键且保留 resources 独有键")
    void projectRootOverridesTestResourcesConfig() throws IOException {
        Path project = Files.createDirectories(root.resolve("resources-order"));
        Path resources = Files.createDirectories(project.resolve("src/test/resources"));
        Files.writeString(resources.resolve("pw.conf"),
                "api.compare.target.base-uri = http://resources.example.com\n"
                        + "api.base.uri.default = http://resources-only.example.com\n",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://project.example.com\n", StandardCharsets.UTF_8);

        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", project.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://project.example.com");
            assertThat(resolver.resolve("api.base.uri.default"))
                    .isEqualTo("http://resources-only.example.com");
        } finally {
            restore("user.dir", previous);
        }
    }

    @Test
    @DisplayName("同目录 pw.properties → pw.conf 的覆盖顺序与 FileConfigResolver 一致")
    void confOverridesPropertiesWithinSameDirectory() throws IOException {
        Path project = Files.createDirectories(root.resolve("conf-order"));
        Path resources = Files.createDirectories(project.resolve("src/test/resources"));
        Files.writeString(resources.resolve("pw.properties"),
                "api.base.uri.default = http://resources-properties.example.com\n", StandardCharsets.UTF_8);
        Files.writeString(resources.resolve("pw.conf"),
                "api.base.uri.default = http://resources-conf.example.com\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pw.properties"),
                "api.compare.target.base-uri = http://project-properties.example.com\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://project-conf.example.com\n", StandardCharsets.UTF_8);

        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", project.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.base.uri.default"))
                    .isEqualTo("http://resources-conf.example.com");
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://project-conf.example.com");
        } finally {
            restore("user.dir", previous);
        }
    }

    @Test
    @DisplayName("行尾单独的 # 也必须被识别为注释")
    void trailingHashAtEndOfLineIsStillAComment() throws IOException {
        Path project = Files.createDirectories(root.resolve("trailing"));
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://new.example.com #\n", StandardCharsets.UTF_8);
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", project.toString());
        try {
            assertThat(new ReactorFileConfigResolver().resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://new.example.com");
        } finally {
            restore("user.dir", previous);
        }
    }

    @Test
    @DisplayName("HOCON/flat 配置中的 http(s) URL 不得被 // 注释规则截断，且行首 // 注释仍生效")
    void urlValueWithDoubleSlashIsNotTruncated() throws IOException {
        Path project = Files.createDirectories(root.resolve("url"));
        Files.writeString(project.resolve("pw.conf"),
                "api.compare.target.base-uri = http://new.example.com:8080/api\n"
                        + "// comment line\n"
                        + "api.base.uri.default = https://legacy.example.com\n",
                StandardCharsets.UTF_8);
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", project.toString());
        try {
            ReactorFileConfigResolver resolver = new ReactorFileConfigResolver();
            assertThat(resolver.resolve("api.compare.target.base-uri"))
                    .isEqualTo("http://new.example.com:8080/api");
            assertThat(resolver.resolve("api.base.uri.default"))
                    .isEqualTo("https://legacy.example.com");
            assertThat(resolver.resolve("// comment line")).isNull();
        } finally {
            restore("user.dir", previous);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
