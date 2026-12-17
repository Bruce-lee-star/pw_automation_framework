package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** L2 → 报告总线的接线契约：SPI 可发现、caseId 同源、kind/engine 不混用。 */
class LifecycleEventSinkContractTest {

    private static final ZonedDateTime FIXED_TIME = ZonedDateTime.of(
            2026, 11, 1, 11, 2, 3, 0, ZoneId.of("Asia/Shanghai"));

    @BeforeEach
    @AfterEach
    void resetLifecycle() {
        if (LifecycleDispatcher.isActive()) {
            String caseId = LifecycleDispatcher.currentCaseId();
            LifecycleDispatcher.finish(CaseHandle.of(caseId, null), TestResult.UNKNOWN, null, 0L);
        }
        ScenarioContext.resetAll();
        LifecycleEventSinkRegistry.install(null);
    }

    @Test
    @DisplayName("SPI 解析到 ReportBus 适配器，未装配时才有 no-op 回落")
    void spiResolvesReportBusSink() {
        assertThat(LifecycleEventSinkRegistry.get()).isInstanceOf(ReportBusLifecycleEventSink.class);
    }

    @Test
    @DisplayName("TDD 用例经 L2 同时绑定 ScenarioContext 与 ReportBus，并写入 kind/engine")
    void dispatcherBindsTddIdentityToReportBus() {
        ReportBus bus = new ReportBus(PwReportsConfig.builder().build());
        bus.startRun();
        List<CaseStartedEvent> started = new ArrayList<>();
        bus.registerSink(new ReportSink() {
            @Override
            public String name() {
                return "l2-contract-test";
            }

            @Override
            public void accept(ReportEvent event) {
                if (event instanceof CaseStartedEvent event1) {
                    started.add(event1);
                }
            }
        });
        LifecycleEventSinkRegistry.install(new ReportBusLifecycleEventSink(() -> bus));
        CaseIdentity identity = CaseIdentity.tdd("JUNIT5", "LifecycleTest", "tdd-case", "1",
                List.of("@smoke"), FIXED_TIME);

        int before = bus.sessionCount();
        CaseHandle handle = LifecycleDispatcher.begin(identity);

        assertThat(ScenarioContext.currentScenarioId()).isEqualTo(identity.caseId());
        assertThat(bus.sessionCount()).isEqualTo(before + 1);
        assertThat(started).hasSize(1);
        assertThat(started.get(0).outcomeId()).isEqualTo(identity.caseId());
        assertThat(started.get(0).kind()).isEqualTo(CaseKind.TDD);
        assertThat(started.get(0).engine()).isEqualTo("JUNIT5");
        assertThat(started.get(0).scenario()).isEqualTo("tdd-case");

        LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 7L);

        assertThat(ScenarioContext.isBound()).isFalse();
        TestOutcome outcome = bus.outcomeSnapshots().stream()
                .filter(o -> identity.caseId().equals(o.getOutcomeId()))
                .findFirst().orElseThrow();
        assertThat(outcome.getResult())
                .isEqualTo(com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.SUCCESS);
        bus.finishRun();
        bus.close();
    }
}
