package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** run 级嵌套/混合引擎的幂等收口契约。 */
public class LifecycleRunDispatcherTest {

    private final List<String> events = new ArrayList<>();
    private LifecycleRunSink previous;

    @Before
    public void installSink() {
        LifecycleRunDispatcher.resetForTest();
        events.clear();
        previous = LifecycleRunSinkRegistry.get();
        LifecycleRunSinkRegistry.install(new LifecycleRunSink() {
            @Override
            public void runStarted(CaseKind kind, String engine) {
                events.add("start:" + kind + ":" + engine);
            }

            @Override
            public void runFinished() {
                events.add("finish");
            }
        });
    }

    @After
    public void restore() {
        LifecycleRunDispatcher.resetForTest();
        LifecycleRunSinkRegistry.install(previous);
    }

    @Test
    public void nestedEnginesProduceOneRunBoundary() {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "TESTNG");

        assertTrue(LifecycleRunDispatcher.isActive());
        assertEquals(List.of("start:TDD:JUNIT5"), events);

        LifecycleRunDispatcher.finishRun();
        assertEquals(List.of("start:TDD:JUNIT5"), events);

        LifecycleRunDispatcher.finishRun();
        assertFalse(LifecycleRunDispatcher.isActive());
        assertEquals(List.of("start:TDD:JUNIT5", "finish"), events);
    }

    @Test
    public void unbalancedFinishIsIgnored() {
        LifecycleRunDispatcher.finishRun();

        assertTrue(events.isEmpty());
        assertFalse(LifecycleRunDispatcher.isActive());
    }
}
