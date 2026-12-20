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

/** run 级嵌套/混合引擎的幂等收口与通知顺序契约。 */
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
        assertEquals(List.of("start:TDD:JUNIT5", "identity:TDD:TESTNG",
                "identity:TDD:JUNIT5"), events);

        LifecycleRunDispatcher.finishRun();
        assertFalse(LifecycleRunDispatcher.isActive());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:TDD:TESTNG",
                "identity:TDD:JUNIT5", "finish"), events);
    }

    @Test
    public void nestedBddEngineRestoresOuterIdentityAfterInnerFinish() {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");

        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.TDD, "JUNIT5"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertNull(LifecycleRunDispatcher.currentIdentity());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:BDD:CUCUMBER",
                "identity:TDD:JUNIT5", "finish"), events);
    }

    @Test
    public void threeLevelNestingRestoresIdentityPerLevel() {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");
        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");

        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.TDD, "JUNIT5"),
                LifecycleRunDispatcher.currentIdentity());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:BDD:CUCUMBER",
                "identity:TDD:JUNIT5"), events);

        LifecycleRunDispatcher.finishRun();
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.TDD, "JUNIT5"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        assertNull(LifecycleRunDispatcher.currentIdentity());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:BDD:CUCUMBER",
                "identity:TDD:JUNIT5", "identity:BDD:CUCUMBER",
                "identity:TDD:JUNIT5", "finish"), events);
    }

    @Test
    public void nestedStartWithDifferentIdentityKeepsNotificationOrder() throws InterruptedException {
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        CountDownLatch innerObserved = new CountDownLatch(1);
        CountDownLatch outerReady = new CountDownLatch(1);
        CountDownLatch innerReady = new CountDownLatch(1);
        LifecycleRunSinkRegistry.install(new LifecycleRunSink() {
            @Override
            public void runStarted(CaseKind kind, String engine) {
                events.add("start:" + kind + ":" + engine);
                startEntered.countDown();
                await(releaseStart);
            }

            @Override
            public void runIdentityChanged(CaseKind kind, String engine) {
                events.add("identity:" + kind + ":" + engine);
                if (kind == CaseKind.BDD) {
                    innerObserved.countDown();
                }
            }
        });

        Thread outer = new Thread(() -> {
            outerReady.countDown();
            LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        }, "outer-start");
        outer.start();
        assertTrue(outerReady.await(5, TimeUnit.SECONDS));
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));

        Thread inner = new Thread(() -> {
            innerReady.countDown();
            LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");
        }, "inner-start");
        inner.start();
        assertTrue(innerReady.await(5, TimeUnit.SECONDS));
        try {
            assertFalse("内层身份提升必须等外层 start 回调完成",
                    innerObserved.await(200, TimeUnit.MILLISECONDS));
        } finally {
            releaseStart.countDown();
            outer.join(5000);
            inner.join(5000);
        }
        assertFalse(outer.isAlive());
        assertFalse(inner.isAlive());
        assertEquals(List.of("start:TDD:JUNIT5", "identity:BDD:CUCUMBER"), events);
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
        LifecycleRunDispatcher.finishRun();
    }

    @Test
    public void finishAndNewStartInterleavingKeepsBoundaryOrder() throws InterruptedException {
        CountDownLatch finishEntered = new CountDownLatch(1);
        CountDownLatch releaseFinish = new CountDownLatch(1);
        CountDownLatch newStartObserved = new CountDownLatch(1);
        CountDownLatch finisherReady = new CountDownLatch(1);
        CountDownLatch starterReady = new CountDownLatch(1);
        LifecycleRunSinkRegistry.install(new LifecycleRunSink() {
            @Override
            public void runStarted(CaseKind kind, String engine) {
                events.add("start:" + kind + ":" + engine);
                if (kind == CaseKind.BDD) {
                    newStartObserved.countDown();
                }
            }

            @Override
            public void runFinished() {
                events.add("finish");
                finishEntered.countDown();
                await(releaseFinish);
            }
        });

        LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
        Thread finisher = new Thread(() -> {
            finisherReady.countDown();
            LifecycleRunDispatcher.finishRun();
        }, "outer-finish");
        finisher.start();
        assertTrue(finisherReady.await(5, TimeUnit.SECONDS));
        assertTrue(finishEntered.await(5, TimeUnit.SECONDS));

        Thread starter = new Thread(() -> {
            starterReady.countDown();
            LifecycleRunDispatcher.startRun(CaseKind.BDD, "CUCUMBER");
        }, "next-start");
        starter.start();
        assertTrue(starterReady.await(5, TimeUnit.SECONDS));
        try {
            assertFalse("新 run 的 start 必须等旧 run 的 finish 回调完成",
                    newStartObserved.await(200, TimeUnit.MILLISECONDS));
        } finally {
            releaseFinish.countDown();
            finisher.join(5000);
            starter.join(5000);
        }
        assertFalse(finisher.isAlive());
        assertFalse(starter.isAlive());
        assertEquals(List.of("start:TDD:JUNIT5", "finish", "start:BDD:CUCUMBER"), events);
        assertTrue(LifecycleRunDispatcher.isActive());
        assertEquals(new LifecycleRunDispatcher.RunIdentity(CaseKind.BDD, "CUCUMBER"),
                LifecycleRunDispatcher.currentIdentity());

        LifecycleRunDispatcher.finishRun();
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

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
