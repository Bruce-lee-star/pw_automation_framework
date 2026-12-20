package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import io.cucumber.plugin.event.Location;
import io.cucumber.plugin.event.Result;
import io.cucumber.plugin.event.Status;
import io.cucumber.plugin.event.TestCase;
import io.cucumber.plugin.event.TestCaseFinished;
import io.cucumber.plugin.event.TestCaseStarted;
import io.cucumber.plugin.event.TestStep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Cucumber 插件必须自己完成 L2 绑定，业务仓不再需要场景钩子。 */
class PwReportPluginLifecycleTest {

    private final List<Throwable> failureSignals = new java.util.ArrayList<>();
    private final List<Throwable> skipSignals = new java.util.ArrayList<>();
    private LifecycleEventSink previous;
    private TestCase testCase;

    @BeforeEach
    void installSink() {
        if (LifecycleDispatcher.isActive()) {
            LifecycleDispatcher.finish(
                    CaseHandle.of(LifecycleDispatcher.currentCaseId(), null), null, null, 0L);
        }
        ScenarioContext.resetAll();
        failureSignals.clear();
        skipSignals.clear();
        previous = LifecycleEventSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public void caseFailed(CaseHandle handle, Throwable error) {
                failureSignals.add(error);
            }

            @Override
            public void caseSkipped(CaseHandle handle, Throwable reason) {
                skipSignals.add(reason);
            }
        });
        testCase = new TestCase() {
            @Override
            public Integer getLine() {
                return 12;
            }

            @Override
            public Location getLocation() {
                return new Location(12, 1);
            }

            @Override
            public String getKeyword() {
                return "Scenario";
            }

            @Override
            public String getName() {
                return "login";
            }

            @Override
            public String getScenarioDesignation() {
                return "login.feature:12";
            }

            @Override
            public List<String> getTags() {
                return List.of();
            }

            @Override
            public List<TestStep> getTestSteps() {
                return List.of();
            }

            @Override
            public URI getUri() {
                return URI.create("file:///features/login.feature");
            }

            @Override
            public UUID getId() {
                return UUID.randomUUID();
            }
        };
    }

    @AfterEach
    void restore() {
        if (LifecycleDispatcher.isActive()) {
            LifecycleDispatcher.finish(
                    CaseHandle.of(LifecycleDispatcher.currentCaseId(), null), null, null, 0L);
        }
        LifecycleEventSinkRegistry.install(previous);
        ScenarioContext.resetAll();
    }

    @Test
    void pluginBindsOneIdentityToContextAndReleasesIt() throws Exception {
        PwReportPlugin plugin = new PwReportPlugin();

        invoke(plugin, "onCaseStarted", new TestCaseStarted(Instant.now(), testCase));

        CaseIdentity identity = LifecycleDispatcher.currentIdentity();
        assertNotNull(identity);
        assertEquals(CaseKind.BDD, identity.kind());
        assertEquals("CUCUMBER", identity.engine());
        assertEquals("file:///features/login.feature", identity.featurePath());
        assertEquals(identity.caseId(), ScenarioContext.currentScenarioId());
        assertEquals(identity.logicalKey(), ScenarioContext.currentLogicalCaseKey());

        invoke(plugin, "onCaseFinished",
                new TestCaseFinished(Instant.now(), testCase,
                        new Result(Status.PASSED, Duration.ZERO, null)));

        assertFalse(ScenarioContext.isBound());
    }

    @Test
    void bddFailureAndSkipEmitL2Signals() throws Exception {
        PwReportPlugin plugin = new PwReportPlugin();
        AssertionError failure = new AssertionError("boom");
        invoke(plugin, "onCaseStarted", new TestCaseStarted(Instant.now(), testCase));
        invoke(plugin, "onCaseFinished",
                new TestCaseFinished(Instant.now(), testCase,
                        new Result(Status.FAILED, Duration.ZERO, failure)));
        assertEquals(1, failureSignals.size());
        assertEquals(failure, failureSignals.get(0));
        assertEquals(0, skipSignals.size());

        invoke(plugin, "onCaseStarted", new TestCaseStarted(Instant.now(), testCase));
        invoke(plugin, "onCaseFinished",
                new TestCaseFinished(Instant.now(), testCase,
                        new Result(Status.SKIPPED, Duration.ZERO, null)));
        assertEquals(1, skipSignals.size());
    }

    private static void invoke(PwReportPlugin plugin, String methodName, Object argument) throws Exception {
        Method method = PwReportPlugin.class.getDeclaredMethod(methodName, argument.getClass());
        method.setAccessible(true);
        method.invoke(plugin, argument);
    }
}
