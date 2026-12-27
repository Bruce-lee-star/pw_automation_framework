package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PwApiCompareLifecycleParticipantTest {

    @TempDir
    Path temp;

    private MavenSession session() {
        MavenExecutionRequest request = new DefaultMavenExecutionRequest();
        request.setBaseDirectory(new java.io.File("."));
        return new MavenSession(null, null, request, new DefaultMavenExecutionResult());
    }

    @Test
    @DisplayName("外层生命周期屏蔽：skipTests/skipITs/maven.test.skip/maven.clean.skip 等写入会话属性")
    void masksOuterLifecycleFlags() {
        MavenSession session = session();
        PwApiCompareLifecycleParticipant.maskOuterLifecycle(session);

        assertThat(session.getUserProperties().getProperty("skipTests")).isEqualTo("true");
        assertThat(session.getRequest().getUserProperties().getProperty("skipTests")).isEqualTo("true");
        assertThat(session.getUserProperties().getProperty("skipITs")).isEqualTo("true");
        assertThat(session.getUserProperties().getProperty("maven.test.skip")).isEqualTo("true");
        assertThat(session.getUserProperties().getProperty("maven.clean.skip")).isEqualTo("true");
        assertThat(session.getSystemProperties().getProperty("maven.failsafe.skip")).isEqualTo("true");
    }

    @Test
    @DisplayName("无 MAVEN_CMD_LINE_ARGS 时回退重建必须保留 MavenExecutionRequest 的选择、profile、settings 与并发参数")
    void fallbackArgsPreservesMavenRequestOptions() {
        MavenSession session = session();
        MavenExecutionRequest request = session.getRequest();
        request.setOffline(true);
        request.setUpdateSnapshots(true);
        request.setSelectedProjects(List.of("pw-reports", "pw-maven-extension"));
        request.setExcludedProjects(List.of("pw-codegen"));
        request.setActiveProfiles(List.of("prod", "ci"));
        request.setInactiveProfiles(List.of("dev"));
        request.setResumeFrom("pw-reports");
        request.setMakeBehavior(MavenExecutionRequest.REACTOR_MAKE_UPSTREAM);
        request.setDegreeOfConcurrency(4);
        request.setPom(new java.io.File("custom/pom.xml"));
        request.setUserSettingsFile(new java.io.File("conf/settings.xml"));
        request.setGlobalSettingsFile(new java.io.File("conf/global-settings.xml"));
        request.setUserToolchainsFile(new java.io.File("conf/toolchains.xml"));
        request.setGlobalToolchainsFile(new java.io.File("conf/global-toolchains.xml"));
        request.setGoals(List.of("verify"));
        request.getUserProperties().setProperty("pw.report.output", "target/reports");
        // 外层屏蔽属性不得泄漏进子构建，否则 Baseline/Target 两轮测试会被跳过。
        request.getUserProperties().setProperty("skipTests", "true");

        List<String> args = PwApiCompareLifecycleParticipant.fallbackArgs(session, request);

        assertThat(args).contains(
                "-o", "-U",
                "-pl", "pw-reports,pw-maven-extension,!pw-codegen",
                "-P", "prod,ci,!dev",
                "-rf", "pw-reports",
                "-am",
                "-T", "4",
                "-f", "custom/pom.xml",
                "-s", "conf/settings.xml",
                "-gs", "conf/global-settings.xml",
                "-t", "conf/toolchains.xml",
                "-gt", "conf/global-toolchains.xml",
                "-Dpw.report.output=target/reports",
                "verify");
        assertThat(args).noneMatch(arg -> arg.startsWith("-DskipTests"));
        assertThat(MavenCommandLine.parse(args).cleanRequested()).isFalse();
    }

    @Test
    @DisplayName("仅 clean 的命令不得屏蔽外层 clean（否则 mvn clean 变成空操作）")
    void cleanOnlyCommandDoesNotMaskOuterCleanLifecycle() throws Exception {
        String previous = System.getProperty("api.compare.target.base-uri");
        try {
            System.setProperty("api.compare.target.base-uri", "http://127.0.0.1:8080");
            assertThat(com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig.enabled())
                    .isTrue();
            MavenSession session = session();
            session.getRequest().setGoals(List.of("clean"));

            new PwApiCompareLifecycleParticipant().afterProjectsRead(session, java.util.Map.of());

            assertThat(session.getUserProperties().getProperty("maven.clean.skip")).isNull();
            assertThat(session.getRequest().getUserProperties().getProperty("skipTests")).isNull();
        } finally {
            if (previous == null) {
                System.clearProperty("api.compare.target.base-uri");
            } else {
                System.setProperty("api.compare.target.base-uri", previous);
            }
        }
    }

    @Test
    @DisplayName("对比编排报告根读取 pw.report.output 配置文件层，与单轮报告目录一致")
    void reportRootHonorsConfiguredReportOutputFileLayer() throws Exception {
        Path project = Files.createDirectories(temp.resolve("configured-report-root"));
        Path resources = Files.createDirectories(project.resolve("src/test/resources"));
        Files.writeString(resources.resolve("pw.properties"),
                "pw.report.output=target/report\n", StandardCharsets.UTF_8);

        String previousUserDir = System.getProperty("user.dir");
        String previousOutput = System.getProperty("pw.report.output");
        Object previousResolvers = resetConfigResolvers();
        System.clearProperty("pw.report.output");
        System.setProperty("user.dir", project.toString());
        try {
            assertThat(PwApiCompareLifecycleParticipant.resolveReportRoot(session(), Map.of(), project))
                    .isEqualTo(project.resolve("target/report").normalize());
        } finally {
            restoreConfigResolvers(previousResolvers);
            restore("user.dir", previousUserDir);
            restore("pw.report.output", previousOutput);
        }
    }

    @Test
    @DisplayName("显式会话属性优先于 pw.report.output 配置文件层")
    void reportRootSessionOverrideBeatsConfigFileLayer() throws Exception {
        Path project = Files.createDirectories(temp.resolve("override-report-root"));
        Files.writeString(project.resolve("pw.properties"),
                "pw.report.output=src/report\n", StandardCharsets.UTF_8);

        String previousUserDir = System.getProperty("user.dir");
        String previousOutput = System.getProperty("pw.report.output");
        Object previousResolvers = resetConfigResolvers();
        System.clearProperty("pw.report.output");
        System.setProperty("user.dir", project.toString());
        try {
            MavenSession session = session();
            session.getUserProperties().setProperty("pw.report.output", "target/custom-report");
            assertThat(PwApiCompareLifecycleParticipant.resolveReportRoot(session, Map.of(), project))
                    .isEqualTo(project.resolve("target/custom-report").normalize());
        } finally {
            restoreConfigResolvers(previousResolvers);
            restore("user.dir", previousUserDir);
            restore("pw.report.output", previousOutput);
        }
    }

    private static Object resetConfigResolvers() throws Exception {
        Field field = com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader.class
                .getDeclaredField("resolvers");
        field.setAccessible(true);
        Object previous = field.get(null);
        field.set(null, null);
        return previous;
    }

    private static void restoreConfigResolvers(Object previous) throws Exception {
        Field field = com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader.class
                .getDeclaredField("resolvers");
        field.setAccessible(true);
        field.set(null, previous);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}