package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.e2e.CucumberIdentityRunner;
import com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.e2e.IdentitySteps;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBusLifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBusLifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationEvidenceSink;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationRunListener;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 真实 Cucumber runner 验收：删除业务 FrameworkHooks 后身份与两轮配对仍闭环。 */
class CucumberIdentityE2ETest {

    private static final String[] PROPERTY_KEYS = {
            "pw.report.output", "api.migration.run-id", "api.migration.role",
            "api.migration.enabled", "api.migration.key-mode", "api.migration.flush.records"
    };

    @TempDir
    Path dir;

    private Map<String, String> savedProperties;
    private ReportBus previousBus;
    private LifecycleEventSink previousEventSink;
    private LifecycleRunSink previousRunSink;

    @BeforeEach
    void setUp() {
        savedProperties = new HashMap<>();
        for (String key : PROPERTY_KEYS) {
            savedProperties.put(key, System.getProperty(key));
        }
        previousBus = ReportBus.getDefault();
        previousEventSink = LifecycleEventSinkRegistry.get();
        previousRunSink = LifecycleRunSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new ReportBusLifecycleEventSink());
        LifecycleRunSinkRegistry.install(new ReportBusLifecycleRunSink());
        LifecycleRunDispatcher.resetForTest();
        ReportBusLifecycleRunSink.resetForTest();
        MigrationEvidenceSink.getDefault().resetForTest();
    }

    @AfterEach
    void tearDown() {
        LifecycleRunDispatcher.resetForTest();
        ReportBusLifecycleRunSink.resetForTest();
        LifecycleEventSinkRegistry.install(previousEventSink);
        LifecycleRunSinkRegistry.install(previousRunSink);
        ReportBus.installDefault(previousBus);
        MigrationEvidenceSink.getDefault().resetForTest();
        for (Map.Entry<String, String> entry : savedProperties.entrySet()) {
            if (entry.getValue() == null) {
                System.clearProperty(entry.getKey());
            } else {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    @Test
    void realCucumberBindsIdentityAndPairsTwoRounds() throws IOException {
        RunResult baseline = runCucumber("e2e-baseline", "BASELINE", dir.resolve("baseline"));
        RunResult candidate = runCucumber("e2e-candidate", "CANDIDATE", dir.resolve("candidate"));

        assertThat(candidate.logicalCaseKey()).isEqualTo(baseline.logicalCaseKey());
        assertThat(baseline.snapshot()).exists();
        assertThat(candidate.snapshot()).exists();

        var comparison = new MigrationComparator().compare(
                baseline.snapshot().getParent(), candidate.snapshot().getParent(), dir.resolve("compare"));
        assertThat(comparison.report().path("summary").path("totalApis").asInt()).isEqualTo(1);
        assertThat(comparison.report().toString()).doesNotContain("API_MISSING", "API_EXTRA");
    }

    @Test
    void cucumberEngineThenJupiterRunRestoresTddIdentity() throws IOException {
        Path output = dir.resolve("mixed-engine");
        Files.createDirectories(output);
        System.setProperty("pw.report.output", output.toString());
        System.setProperty("api.migration.run-id", "e2e-mixed");
        System.setProperty("api.migration.role", "BASELINE");
        System.setProperty("api.migration.enabled", "true");
        System.setProperty("api.migration.key-mode", "CASE_STEP");
        System.setProperty("api.migration.flush.records", "1");

        IdentitySteps.CucumberCapture.reset();
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(output).build());
        ReportBus.installDefault(bus);
        MigrationEvidenceSink.getDefault().resetForTest();

        // 外层 JUnit5 launcher 先开跑；Cucumber engine 结束后必须恢复 TDD 身份，
        // 否则后续同 launcher 的 Jupiter 用例会被 BDD 互斥门控误抑制。
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        org.junit.runner.Result junit = new org.junit.runner.JUnitCore()
                .run(CucumberIdentityRunner.class);
        assertThat(junit.getFailures()).isEmpty();
        assertThat(junit.wasSuccessful()).isTrue();

        assertThat(LifecycleRunDispatcher.currentIdentity())
                .isEqualTo(new LifecycleRunDispatcher.RunIdentity(CaseKind.TDD, "JUNIT5"));
        assertThat(bus.runKind()).isEqualTo(CaseKind.TDD);
        assertThat(bus.runEngine()).isEqualTo("JUNIT5");
        assertThat(bus.outcomeSnapshots()).hasSize(1);

        LifecycleRunDispatcher.finishRun();
    }

    private RunResult runCucumber(String runId, String role, Path output) throws IOException {
        Files.createDirectories(output);
        System.setProperty("pw.report.output", output.toString());
        System.setProperty("api.migration.run-id", runId);
        System.setProperty("api.migration.role", role);
        System.setProperty("api.migration.enabled", "true");
        System.setProperty("api.migration.key-mode", "CASE_STEP");
        System.setProperty("api.migration.flush.records", "1");

        IdentitySteps.CucumberCapture.reset();
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(output).build());
        ReportBus.installDefault(bus);
        MigrationEvidenceSink.getDefault().resetForTest();

        org.junit.runner.Result junit = new org.junit.runner.JUnitCore()
                .run(CucumberIdentityRunner.class);
        assertThat(junit.getFailures()).isEmpty();
        assertThat(junit.wasSuccessful()).isTrue();
        assertThat(MigrationEvidenceSink.getDefault().captureErrorCount()).isZero();
        assertThat(MigrationEvidenceSink.getDefault().recordedCount()).isEqualTo(1);

        String caseId = IdentitySteps.CucumberCapture.caseId;
        String logicalKey = IdentitySteps.CucumberCapture.logicalCaseKey;
        assertThat(caseId).isNotBlank();
        assertThat(logicalKey).startsWith("BDD|");

        TestOutcome outcome = onlyOutcome(bus);
        assertThat(outcome.getUserStory().getStoryName()).isNotBlank();
        assertThat(outcome.getName()).isEqualTo("stable identity reaches report and evidence");

        MigrationRunListener.CaseMeta meta = MigrationRunListener.installed(bus).lookup(caseId);
        assertThat(meta).isNotNull();
        assertThat(meta.feature()).isNotBlank();
        assertThat(meta.status()).isEqualTo("SUCCESS");

        Path snapshot = MigrationEvidenceSink.getDefault().merge();
        return new RunResult(caseId, logicalKey, snapshot);
    }

    private static TestOutcome onlyOutcome(ReportBus bus) {
        assertThat(bus.outcomeSnapshots()).hasSize(1);
        return bus.outcomeSnapshots().get(0);
    }

    private record RunResult(String caseId, String logicalCaseKey, Path snapshot) {
    }
}
