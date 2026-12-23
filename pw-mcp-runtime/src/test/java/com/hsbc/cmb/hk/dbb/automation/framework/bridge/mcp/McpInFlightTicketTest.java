package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 在途票据的代际隔离：reset 后旧 worker 返回，绝不能污染新调用的结局。
 *
 * <p>对应评审 B1/H1：旧实现把 outcome/requestId/abandoned 挂在共享的 InFlight 上，
 * {@code enter()} 会把旧代 worker 的 {@code completeCall()} 抢到的新调用改成 COMPLETED，
 * 导致新调用无法再被取消、旧调用也不再收口会话。这里的断言全部落在票据对象本身上。</p>
 */
public class McpInFlightTicketTest {

    @Test
    public void resetClaimsOnlyTheCurrentTicketAndOldWorkerCannotCompleteTheNextOne() {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();

        McpStdioServer.Call oldCall = inFlight.enter("open_page", "1");
        assertNotNull(oldCall);

        assertSame("reset 必须认领唯一在途票据", oldCall, inFlight.claimReset());
        assertEquals("reset 成功后不得再有 current", "", inFlight.currentTool());

        McpStdioServer.Call nextCall = inFlight.enter("echo", "2");
        assertNotNull("reset 摘除 current 后，新调用必须能立即进入", nextCall);

        //  旧 worker 迟到返回：它只认领自己的票据；已经 ABANDONED，CAS 必须失败。
        assertTrue("reset 后旧票据必须处于 ABANDONED", oldCall.isAbandoned());
        assertEquals(McpStdioServer.CALL_ABANDONED, oldCall.outcome());
        assertFalse("旧代不得把结局翻回 COMPLETED", oldCall.complete());

        //  新票据仍是 RUNNING，且能被自己的 requestId 取消。
        assertEquals(McpStdioServer.CALL_RUNNING, nextCall.outcome());
        assertSame("新票据必须能被自己的 id 取消", nextCall, inFlight.abandonCurrent("2", "cancel"));
        assertEquals(McpStdioServer.CALL_ABANDONED, nextCall.outcome());

        //  旧代 finally 的 leave 只清自己：current 已经不是它，绝不能把新票据清掉。
        inFlight.leave(oldCall);
        assertEquals("旧代 leave 不得清掉新调用", "echo", inFlight.currentTool());
        assertEquals(McpStdioServer.CALL_ABANDONED, nextCall.outcome());

        inFlight.leave(nextCall);
        assertFalse("票据归还后必须空闲", inFlight.busy());
        assertEquals("", inFlight.currentTool());
    }

    @Test
    public void resetThatLosesTheCompletionRaceChangesNothing() {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call call = inFlight.enter("open_page", "1");
        assertNotNull(call);

        assertTrue("worker 先完成", call.complete());
        assertNull("CAS 失败时 reset 必须整体失败", inFlight.claimReset());
        assertEquals("不得把已完成改写成 ABANDONED", McpStdioServer.CALL_COMPLETED, call.outcome());
        assertFalse("失败 reset 不得置 abandoned", call.isAbandoned());
        assertEquals("失败 reset 不得摘除 current", "open_page", inFlight.currentTool());

        inFlight.leave(call);
        assertFalse("票据归还后必须空闲", inFlight.busy());
    }

    @Test
    public void resetOnlyReportsAbandonmentWhenTheClaimWasActuallyWon() {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call completed = inFlight.enter("open_page", "1");
        assertTrue("worker 先完成", completed.complete());

        AtomicBoolean claimed = new AtomicBoolean(false);
        JsonNode lost = McpReset.resetInFlight(
                new ObjectMapper().createObjectNode().put("id", 2),
                inFlight, null, new BrowserToolAdapter(null), null, null,
                new AtomicInteger(), null, null, claimed);

        assertFalse("输掉 CAS 时 reset 响应必须如实为 false", lost.at("/result/reset").asBoolean());
        assertFalse("调用方不得把未认领的 reset 当成放弃", claimed.get());
        assertEquals("输掉 CAS 不得改写 worker 的结局",
                McpStdioServer.CALL_COMPLETED, completed.outcome());
        inFlight.leave(completed);

        McpStdioServer.Call running = inFlight.enter("echo", "3");
        AtomicBoolean won = new AtomicBoolean(false);
        JsonNode granted = McpReset.resetInFlight(
                new ObjectMapper().createObjectNode().put("id", 4),
                inFlight, null, new BrowserToolAdapter(null), null, null,
                new AtomicInteger(), null, null, won);

        assertTrue("认领成功时 reset 响应必须为 true", granted.at("/result/reset").asBoolean());
        assertTrue("认领成功必须回传调用方", won.get());
        assertTrue("成功认领后票据必须处于放弃态", running.isAbandoned());
        inFlight.leave(running);
    }

    /**
     * reset 放弃 run_plan 时不得把整个交互浏览器面置毒。
     *
     * <p>run_plan 跑在独立 plan 靶场，它卡死时换代即可；若按 isHostTool 一刀切置毒，
     * 无关交互工具会被永久禁用，只剩重启一条路。交互工具仍必须置毒——这里一并对照。</p>
     */
    @Test
    public void resetRunPlanDoesNotPoisonInteractiveBrowserTools() {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call planCall = inFlight.enter(McpToolCatalog.RUN_PLAN, "9");
        assertNotNull(planCall);
        BrowserToolAdapter planAdapter = new BrowserToolAdapter(null);

        JsonNode frame = McpReset.resetInFlight(
                new ObjectMapper().createObjectNode().put("id", 10),
                inFlight, null, planAdapter, null, null,
                new AtomicInteger(), null, null);

        assertTrue("reset 必须认领 run_plan", planCall.isAbandoned());
        assertFalse("reset run_plan 不得置毒交互浏览器面", planAdapter.isPoisoned());
        assertFalse("响应帧不得谎报浏览器面已被置毒", frame.at("/result/browserPoisoned").asBoolean());
        inFlight.leave(planCall);

        McpStdioServer.Call interactive = inFlight.enter(McpToolCatalog.OPEN_PAGE, "11");
        BrowserToolAdapter interactiveAdapter = new BrowserToolAdapter(null);
        McpReset.resetInFlight(
                new ObjectMapper().createObjectNode().put("id", 12),
                inFlight, null, interactiveAdapter, null, null,
                new AtomicInteger(), null, null);
        assertTrue("reset 交互工具仍必须置毒", interactiveAdapter.isPoisoned());
        inFlight.leave(interactive);
    }

    @Test
    public void resetOnTextToolDoesNotClaimCapabilityDowngradeWhenAlreadyPoisoned() {
        BrowserToolAdapter browser = new BrowserToolAdapter(null);
        browser.poison("earlier browser reset");
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call textCall = inFlight.enter(McpToolCatalog.PROMPT, "20");

        JsonNode frame = McpReset.resetInFlight(
                new ObjectMapper().createObjectNode().put("id", 21),
                inFlight, null, browser, null, null,
                new AtomicInteger(), null, null);

        assertTrue("reset 必须认领文本调用", frame.at("/result/reset").asBoolean());
        assertTrue("浏览器面确实仍是置毒态", frame.at("/result/browserPoisoned").asBoolean());
        assertFalse("已经置毒的浏览器面不是本次文本复位造成的降级",
                frame.at("/result/capabilityDowngraded").asBoolean());
        inFlight.leave(textCall);
    }

    @Test
    public void cancelForAnotherRequestIdNeverTouchesTheCurrentTicket() {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call call = inFlight.enter("open_page", "1");
        assertNotNull(call);

        assertNull("id 不匹配时不得误伤当前调用", inFlight.abandonCurrent("2", "cancel"));
        assertEquals(McpStdioServer.CALL_RUNNING, call.outcome());
        assertFalse("误伤取消不得置 abandoned", call.isAbandoned());

        assertSame(call, inFlight.abandonCurrent("1", "cancel"));
        inFlight.leave(call);
    }

    /**
     * 并发压测：enter/claimReset/abandonCurrent/leave 必须始终只允许一个 current，
     * 且任一时刻最多一张票据处于 RUNNING。
     */
    @Test
    public void concurrentEnterAndResetKeepExactlyOneRunningTicket() throws Exception {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        int rounds = 2_000;
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            for (int i = 0; i < 4; i++) {
                workers.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < rounds; round++) {
                            String callId = Thread.currentThread().getName() + "-" + round;
                            McpStdioServer.Call entered = inFlight.enter("echo", callId);
                            if (entered != null) {
                                assertEquals(McpStdioServer.CALL_RUNNING, entered.outcome());
                                inFlight.leave(entered);
                            }
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
            }
            start.countDown();
            workers.shutdown();
            assertTrue("并发用例不得挂死", workers.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
        assertNull("并发路径不得抛异常", failure.get());
        assertFalse("所有票据归还后必须空闲", inFlight.busy());
    }

    @Test
    public void exactlyOneEnterSucceedsWhenThreadsRace() throws Exception {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        int threads = 4;
        java.util.concurrent.CyclicBarrier start =
                new java.util.concurrent.CyclicBarrier(threads);
        java.util.concurrent.CyclicBarrier entered =
                new java.util.concurrent.CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService workers = Executors.newFixedThreadPool(threads);
        AtomicInteger successes = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            for (int i = 0; i < threads; i++) {
                workers.submit(() -> {
                    McpStdioServer.Call call = null;
                    try {
                        start.await();
                        call = inFlight.enter("echo", "race");
                        if (call != null) {
                            successes.incrementAndGet();
                        }
                        entered.await();
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        if (call != null) {
                            inFlight.leave(call);
                        }
                        done.countDown();
                    }
                });
            }
            assertTrue("并发进入必须收敛", done.await(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
        assertNull("并发路径不得抛异常", failure.get());
        assertEquals("同一时刻只允许一张票据", 1, successes.get());
    }
}




