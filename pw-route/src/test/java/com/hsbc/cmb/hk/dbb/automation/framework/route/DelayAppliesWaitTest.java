package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.RoutePatterns;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dispatch.RouteDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.exec.RouteDelayScheduler;
import com.hsbc.cmb.hk.dbb.automation.framework.testsupport.TestAwaits;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DELAY 真实时延契约（P1 修复回归）：
 * <ul>
 *   <li><b>修复断言①</b>：dispatch（事件线程）返回后，延迟窗口内 <b>绝不能发生</b> resume——
 *       历史缺陷是 delayedExecutor 调度后又立即 resume + 终结，delay 空操作；</li>
 *   <li><b>修复断言②</b>：延迟窗口结束后 resume 必然发生，且真实时延 ≥ delay 值
 *       （允许调度余量，取 delay 的 5/6 作为下限）；</li>
 *   <li><b>对照 playwright-java-1.62.0</b> {@code Router.handle}：handler 返回 pending 后
 *       请求由驱动挂起，只能被异步终结——本测试断言的就是这条契约。</li>
 * </ul>
 *
 * <p><b>墙钟抖动治理（2026-11-29）</b>：本类曾用「固定 5s 窗口 + 轮询 drain」断言"到点必 resume"，
 * 在全模块同一 JVM 重复跑时约 1/5 概率偶发失败（单独跑本类恒绿）。抓到现场后确认<b>不是 delay 语义回归</b>：
 * {@code startedDelta=0, backlog=1, rejected=0}、{@code System.nanoTime()} 全程单调、队列里任务剩余延迟为负
 * （已到期），而 {@code route-delay} 线程仍停在 {@code DelayedWorkQueue.take → awaitNanos} ——
 * 即 <b>helper 线程唤醒被拖后</b>（实测常态 100ms 量级、极端数秒）。
 * 现统一走 {@link TestAwaits}：等的是 resume <b>事件</b>，失败判定上限由该原语统一提供，语义断言一条未放宽。</p>
 */
public class DelayAppliesWaitTest {

    private BrowserContext ctx;
    private RouteRuntime rt;

    private BrowserContext mockContext() {
        ctx = mock(BrowserContext.class);
        when(ctx.route(anyString(), any(), any())).thenReturn(mock(AutoCloseable.class));
        doAnswer(inv -> null).when(ctx).onClose(any());
        rt = RouteEngine.runtimeOf(ctx);
        return ctx;
    }

    @After
    public void cleanup() {
        if (ctx != null) {
            RouteEngine.shutdown(ctx);
        }
    }

    private Consumer<Route> handlerFor(String urlPattern) {
        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Route>> handlerCaptor = ArgumentCaptor.forClass((Class) Consumer.class);
        verify(ctx, org.mockito.Mockito.atLeastOnce()).route(urlCaptor.capture(), handlerCaptor.capture(), any());
        List<String> urls = urlCaptor.getAllValues();
        List<Consumer<Route>> handlers = handlerCaptor.getAllValues();
        for (int i = urls.size() - 1; i >= 0; i--) {
            if (urls.get(i).equals(RoutePatterns.normalize(urlPattern))) {
                return handlers.get(i);
            }
        }
        throw new AssertionError("no handler bound for pattern: " + urlPattern);
    }

    private Request mockRequest(String url, String method) {
        Request request = mock(Request.class);
        when(request.url()).thenReturn(url);
        when(request.method()).thenReturn(method);
        when(request.headers()).thenReturn(Map.of());
        when(request.postData()).thenReturn(null);
        when(request.resourceType()).thenReturn("xhr");
        when(request.isNavigationRequest()).thenReturn(false);
        Frame frame = mock(Frame.class);
        when(frame.parentFrame()).thenReturn(null);
        when(request.frame()).thenReturn(frame);
        return request;
    }

    private Route mockRoute(String url) {
        Request request = mockRequest(url, "GET");
        Route route = mock(Route.class);
        when(route.request()).thenReturn(request);
        return route;
    }

    /**
     * 事件驱动等待 resume：main 业务线程循环 drain（方案 B：协议动作在 main 串行执行），直到 resume 发生。
     *
     * <p>等待上限由 {@link TestAwaits#FAILURE_DETECTOR_MS} 统一提供（只作失败判定，不是被测时延）；
     * 超时由 {@link TestAwaits} 抛出带现场的断言（已等时长/轮次/nanoTime 单调性 + 调度池现场）。
     *
     * @param description 事件描述，需自带业务含义（它就是失败时的断言文案）
     */
    private void awaitResume(String description, AtomicLong resumeAtNanos, long startedBefore)
            throws InterruptedException {
        TestAwaits.event(description)
                .pump(rt::drainMainThreadActions)
                .diagnostics(() -> schedulerDiagnostics(startedBefore))
                .until(() -> resumeAtNanos.get() >= 0L);
        rt.drainMainThreadActions();
    }

    /** 失败现场：调度池计数 + 队列剩余延迟 + 调度线程栈（区分"没入队/没被取出/被占死"）。 */
    private static String schedulerDiagnostics(long startedBefore) {
        return "startedDelta=" + (RouteDelayScheduler.startedCount() - startedBefore)
                + ", backlog=" + RouteDelayScheduler.backlog()
                + ", started=" + RouteDelayScheduler.startedCount()
                + ", rejected=" + RouteDelayScheduler.rejectedCount()
                + ", maxStartLatenessMs="
                + TimeUnit.NANOSECONDS.toMillis(RouteDelayScheduler.maxStartLatenessNanos())
                + ", queue=" + schedulerQueueSnapshot()
                + ", threads=" + TestAwaits.threadStacks(RouteDelayScheduler.THREAD_NAME_PREFIX);
    }

    /**
     * 调度池队列里每个任务的<b>剩余延迟</b>：区分「任务未入队 / 已入队但没被取出 / 已到期却被延后」。
     * 只读诊断（反射仅取私有的 {@code SCHED} 静态字段，之后全用公开 API）。
     */
    private static String schedulerQueueSnapshot() {
        try {
            java.lang.reflect.Field field = RouteDelayScheduler.class.getDeclaredField("SCHED");
            field.setAccessible(true);
            java.util.concurrent.ScheduledThreadPoolExecutor sched =
                    (java.util.concurrent.ScheduledThreadPoolExecutor) field.get(null);
            java.util.concurrent.BlockingQueue<Runnable> queue = sched.getQueue();
            StringBuilder sb = new StringBuilder("<").append(queue.size()).append(">: ");
            for (Runnable queued : queue) {
                if (queued instanceof java.util.concurrent.Delayed delayed) {
                    sb.append(delayed.getDelay(TimeUnit.MILLISECONDS)).append("ms ");
                } else {
                    sb.append(queued.getClass().getSimpleName()).append(' ');
                }
            }
            return sb.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "<unavailable: " + e + ">";
        }
    }

    @Test
    public void delayActuallyWaitsBeforeResume() throws Exception {
        long delayMs = 1000; // DSL 单位为秒：delay(1) = 1000ms
        mockContext();
        RouteDsl.on(ctx)
                .api("/api/pay/**")
                .delay(1)
                .done()
                .start();
        Consumer<Route> handler = handlerFor("/api/pay/**");
        Route route = mockRoute("http://h/api/pay/1");
        AtomicLong resumeAtNanos = new AtomicLong(-1);
        doAnswer(inv -> {
            resumeAtNanos.set(System.nanoTime());
            return null;
        }).when(route).resume();

        long t0 = System.nanoTime();
        long startedBefore = RouteDelayScheduler.startedCount();
        handler.accept(route); // 事件线程：应返回 pending，不阻塞

        // 修复断言①：dispatch 返回后延迟窗口内绝不可 resume（历史缺陷=立即放行）
        Thread.sleep(120);
        assertEquals("DELAY 期间请求被立即放行--delay 空操作（P1 缺陷未修复或回归）", -1L, resumeAtNanos.get());

        // 修复断言②：延迟窗口结束后 resume 必然发生，真实时延 ≥ delay 的 5/6
        awaitResume("延迟任务未执行（claim 被 sweep 兜底或异常，resume 从未发生）", resumeAtNanos, startedBefore);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(resumeAtNanos.get() - t0);
        assertTrue(
                "真实时延不足: " + elapsedMs + "ms（要求 delay=" + delayMs + "ms）| "
                        + schedulerDiagnostics(startedBefore), elapsedMs >= delayMs * 5 / 6);
    }

    @Test
    public void randomDelayWithInvertedRangeStillWaits() throws Exception {
        // 配置失误：min > max（randomDelay(1, 0) = min 1000ms > max 0ms）——不得产生负延迟/立即放行
        mockContext();
        RouteDsl.on(ctx)
                .api("/api/order/**")
                .delay(1)
                .randomDelay(1, 0)
                .done()
                .start();
        Consumer<Route> handler = handlerFor("/api/order/**");
        Route route = mockRoute("http://h/api/order/1");
        AtomicLong resumeAtNanos = new AtomicLong(-1);
        doAnswer(inv -> {
            resumeAtNanos.set(System.nanoTime());
            return null;
        }).when(route).resume();

        long t0 = System.nanoTime();
        long startedBefore = RouteDelayScheduler.startedCount();
        handler.accept(route);

        Thread.sleep(100);
        assertEquals("randomDelay 配置反转时仍立即放行--负延迟未被钳制", -1L, resumeAtNanos.get());

        awaitResume("randomDelay 任务未执行（resume 从未发生）", resumeAtNanos, startedBefore);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(resumeAtNanos.get() - t0);
        // 钳制后 min=1000ms、max=1000ms → delay=1000ms；断言真实等待 ≥ 800ms（钳制语义生效，非负）
        assertTrue("randomDelay 反转区间钳制后时延仍不足: " + elapsedMs + "ms | "
                + schedulerDiagnostics(startedBefore), elapsedMs >= 800);
    }

    /**
     * 方案 B 可选通道（2026-10-11）：main 队列交付模式 —— 到点回调只入队（调度线程零协议调用），
     * resume 由 main {@code drainMainThreadActions()} 串行执行。配套 {@code RouteDsl.waitForUiFunction}
     * （UI 等待循环内周期 drain）可达成「零非 main 协议调用」。
     *
     * <p><b>2026-11-29 墙钟抖动修复</b>：原先「睡 1100ms → <b>只 drain 一次</b>」等价于要求延迟任务在
     * [1000ms, 1100ms] 这 100ms 内完成出队并执行；实测调度线程 park 唤醒在压力下会晚 100ms 量级
     * （现场：{@code queue=<1>: -135ms} 且 worker 仍在 {@code awaitNanos}），于是偶发失败。
     * 现改为事件驱动 drain，语义（未 drain 不得 resume、drain 后必须 resume）不变。
     */
    @Test
    public void mainQueueModeDeliversOnlyAfterMainDrain() throws Exception {
        RouteDispatcher.setDelayDeliveryMainQueue(true);
        try {
            mockContext();
            RouteDsl.on(ctx)
                    .api("/api/queue/**")
                    .delay(1)
                    .done()
                    .start();
            Consumer<Route> handler = handlerFor("/api/queue/**");
            Route route = mockRoute("http://h/api/queue/1");
            AtomicLong resumeAtNanos = new AtomicLong(-1);
            doAnswer(inv -> {
                resumeAtNanos.set(System.nanoTime());
                return null;
            }).when(route).resume();

            long t0 = System.nanoTime();
            long startedBefore = RouteDelayScheduler.startedCount();
            handler.accept(route);

            // 到点后（未 drain）：resume 不得由调度线程执行（入队模式 = 调度线程零协议调用）
            Thread.sleep(1_100);
            assertEquals("main-queue 模式：未 drain 时调度线程不得执行 resume（协议调用只在 main）",
                    -1L, resumeAtNanos.get());

            // main drain → resume 在 main 串行执行（≥ delay 的 5/6，语义不变）
            awaitResume("main-queue 模式：drain 后 resume 必须发生", resumeAtNanos, startedBefore);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(resumeAtNanos.get() - t0);
            assertTrue("main-queue 模式真实时延不足: " + elapsedMs + "ms（要求 delay=1000ms）| "
                            + schedulerDiagnostics(startedBefore),
                    elapsedMs >= 800);
        } finally {
            RouteDispatcher.setDelayDeliveryMainQueue(false);
        }
    }
}
