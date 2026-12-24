package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
}