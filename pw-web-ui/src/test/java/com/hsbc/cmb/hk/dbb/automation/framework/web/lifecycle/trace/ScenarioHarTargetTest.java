package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.ContextOutcomeBinding;
import com.microsoft.playwright.BrowserContext;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** HAR 落点解析：context 绑定 outcomeId 优先，绝不用"最近活动用例"替代。 */
public class ScenarioHarTargetTest {

    @Test
    public void contextBindingWinsOverGlobalActiveOutcomeFallback() {
        BrowserContext context = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(context, "context-case");

        ReportingBridge previous = ReportingBridgeRegistry.get();
        ReportingBridge bridge = mock(ReportingBridge.class);
        when(bridge.harTargetByOutcomeId("context-case"))
                .thenReturn(Path.of("reports", "context-case", "har.raw.har"));
        when(bridge.harTarget()).thenReturn(Path.of("reports", "latest-case", "har.raw.har"));
        ReportingBridgeRegistry.install(bridge);
        try {
            assertEquals(Path.of("reports", "context-case", "har.raw.har"),
                    ScenarioHarRecorder.resolveHarTarget(context, "fallback.har"));
        } finally {
            ContextOutcomeBinding.unbind(context);
            ReportingBridgeRegistry.install(previous);
        }
    }

    @Test
    public void missingBoundCaseTargetDoesNotFallBackToAnotherActiveCase() {
        BrowserContext context = mock(BrowserContext.class);
        ContextOutcomeBinding.bind(context, "context-case");

        ReportingBridge previous = ReportingBridgeRegistry.get();
        ReportingBridge bridge = mock(ReportingBridge.class);
        when(bridge.harTargetByOutcomeId("context-case")).thenReturn(null);
        when(bridge.harTarget()).thenReturn(Path.of("reports", "latest-case", "har.raw.har"));
        ReportingBridgeRegistry.install(bridge);
        try {
            assertEquals(Paths.get(HarRecordingConfig.directory(), "fallback.har"),
                    ScenarioHarRecorder.resolveHarTarget(context, "fallback.har"));
        } finally {
            ContextOutcomeBinding.unbind(context);
            ReportingBridgeRegistry.install(previous);
        }
    }

    @Test
    public void currentContextPrefersOutcomeIdThenFallsBackToConfiguredDir() {
        ReportingBridge previous = ReportingBridgeRegistry.get();
        ReportingBridge bridge = mock(ReportingBridge.class);
        when(bridge.currentOutcomeId()).thenReturn("case-7");
        when(bridge.harTargetByOutcomeId("case-7"))
                .thenReturn(Path.of("reports", "case-7", "har.raw.har"));
        ReportingBridgeRegistry.install(bridge);
        try {
            assertEquals(Path.of("reports", "case-7", "har.raw.har"),
                    ScenarioHarRecorder.resolveHarTargetForCurrentContext("fallback.har"));
        } finally {
            ReportingBridgeRegistry.install(previous);
        }
    }

    @Test
    public void noReportBridgeFallsBackToConfiguredDir() {
        ReportingBridge previous = ReportingBridgeRegistry.get();
        ReportingBridge bridge = mock(ReportingBridge.class);
        when(bridge.currentOutcomeId()).thenReturn(null);
        when(bridge.harTarget()).thenReturn(null);
        ReportingBridgeRegistry.install(bridge);
        try {
            assertEquals(Paths.get(HarRecordingConfig.directory(), "fallback.har"),
                    ScenarioHarRecorder.resolveHarTargetForCurrentContext("fallback.har"));
        } finally {
            ReportingBridgeRegistry.install(previous);
        }
    }
}
