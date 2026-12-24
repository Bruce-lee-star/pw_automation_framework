package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PwApiCompareLifecycleParticipantTest {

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
}