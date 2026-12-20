package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** run 级嵌套/混合引擎的幂等收口契约。 */
public class LifecycleRunDispatcherTest {

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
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
            public void runIdentityChanged(CaseKind kind, String engine) {
                events.add("identity:" + kind + ":" + engine);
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
        assertEquals(List.of("start:TDD:JUNIT5", "identity:TDD:TESTNG"), events);

        LifecycleRunDispatcher.finishRun();
        assertEquals(List.of("start:TDD:JUNIT5", "identity:TDD:TESTNG"), events);

        LifecycleRunDispatcher.finishRun();
        assertFalse(LifecycleRunDispatcher.isActive());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:TDD:TESTNG", "finish"), events);
    }

    @Test
    public void nestedBddEnginePromotesRunIdentityUntilOutermostFinish() {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");

        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertNull(LifecycleRunDispatcher.currentIdentity());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:BDD:CUCUMBER", "finish"), events);
    }

    @Test
    public void overlappingStartFinishDrivesExactlyOneBoundary() throws InterruptedException {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch started = new CountDownLatch(threads);
        CountDownLatch releaseFinish = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
                started.countDown();
                try {
                    releaseFinish.await();
                    LifecycleRunDispatcher.finishRun();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    finished.countDown();
                }
            });
        }
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(LifecycleRunDispatcher.isActive());
        assertEquals(List.of("start:TDD:JUNIT5"), events);

        releaseFinish.countDown();
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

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
