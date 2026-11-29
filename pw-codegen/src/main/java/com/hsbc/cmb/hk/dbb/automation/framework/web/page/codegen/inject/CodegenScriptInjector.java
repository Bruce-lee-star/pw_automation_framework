package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.inject;

import com.hsbc.cmb.hk.dbb.automation.framework.core.concurrent.FrameworkThreads;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.LocatorCoreScript;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.quiet.CodegenQuiet;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 把 {@code codegen-inject.js}（role 算法 + recorder）经 {@code addInitScript} 注入被测页。
 *
 * <p>addInitScript 在文档创建早期运行、且随导航自动重挂，故每次页面切换/刷新都不需要重新注入。
 * 脚本内定义 {@code window.__CODEGEN__}，供 CDP 抽取层调用；recorder 监听真实操作并经
 * {@code window.__codegenEvent} 桥回 Java。
 */
public final class CodegenScriptInjector {

    private static final Logger log = LoggerFactory.getLogger(CodegenScriptInjector.class);

    /** 导航事件回调运行在 Playwright 派发线程：补注必须切到后台线程，不能在那里 evaluate。 */
    private static final ExecutorService REINJECT = Executors.newSingleThreadExecutor(
            //  角色 = 承载截止时间：补注迟了，新文档上的拾取会静默失效（binding 未建立）。
            FrameworkThreads.factory("codegen-reinject", FrameworkThreads.Role.LATENCY_CRITICAL));
    /** 每个 Page 只注册一次导航监听，避免多次 inject 叠加回调。 */
    private static final Set<Page> NAV_LISTENERS = Collections.newSetFromMap(new WeakHashMap<>());
    /** 每页导航任务序号：连续导航时只执行最后一条，避免排队任务重复 probe/inject/status evaluate。 */
    private static final Map<Page, AtomicInteger> NAV_SEQ =
            Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * 导航补注成功后的页级回调：用于把 Java 侧当前 pick status（高亮开关 / 状态条）重新推给新文档。
     * WeakHashMap 避免监听器长期持有已关闭 Page；值不反向引用 Page，不会阻止回收。
     */
    private static final Map<Page, Consumer<Frame>> NAV_AFTER_INJECT =
            Collections.synchronizedMap(new WeakHashMap<>());

    private CodegenScriptInjector() {}

    /**
     * 注入脚本 = {@code locator-core.js}（公共定位逻辑，唯一来源）+ 注入侧模板，由
     * {@link LocatorCoreScript} 在类加载期拼装。
     *
     * <p>拼装失败抛的是 {@link ExceptionInInitializerError}（{@code Error} 而非 {@code Exception}），
     * 下面的 {@code catch (Exception)} 不会把它吞成「静默不注入」——静默失效是这类脚本最难查的故障。
     */
    private static String readScript() {
        return LocatorCoreScript.inject();
    }

    /**
     * 注入 codegen-inject.js 到指定页面（<b>当前文档立即生效</b>，后续导航继续生效）。
     *
     * <p>{@code addInitScript} 只对<b>之后加载</b>的文档运行，对"已经打开的页面"不生效——
     * 登录页早已加载完毕，只注册 addInitScript 会导致 {@code window.__CODEGEN__} 根本不存在
     * （拾取靠 CDP 自包含函数仍可用，但录制器永远收不到事件，表现为 Recorded Steps 恒空）。
     * 故额外 {@code evaluate} 一次让当前文档立即生效；脚本按完整 API 做幂等保护，重复求值安全。
     */
    public static void inject(Page page) {
        inject(page, null);
    }

    /**
     * 与 {@link #inject(Page)} 相同，但额外登记「导航补注后」回调。
     *
     * <p>新文档里的高亮开关 / 状态条是 document 局部状态，脚本重建后不会自动带上 Java 侧当前 pick status；
     * 回调在后台补注线程执行，由调用方把状态重新推到刚导航完成的 frame。
     */
    public static void inject(Page page, Consumer<Frame> afterNavigationInject) {
        if (afterNavigationInject != null) {
            NAV_AFTER_INJECT.put(page, afterNavigationInject);
        }
        String js = readScript();
        if (js.isEmpty()) return;
        try {
            CodegenQuiet.bounded("codegen-add-init-script:page", () -> page.addInitScript(js));
            page.evaluate(js);
            // 已存在的子 frame（含 iframe 承载的登录表单）在本次注入之前就加载完了，addInitScript 覆盖不到，
            // 必须逐个求值；否则 iframe 内的点击/输入没有任何监听器 → 拾取与录制双双静默失效。
            int frames = 0;
            for (Frame f : page.frames()) {
                if (f == page.mainFrame()) continue;
                try {
                    f.evaluate(js);
                    frames++;
                } catch (Exception e) {
                    log.debug("[codegen][inject] sub frame inject skipped ({}): {}", f.url(), e.getMessage());
                }
            }
            log.info("[codegen][inject] codegen-inject.js injected into inspected page "
                    + "(current document + {} sub frame(s) + future navigations)", frames);
            final String readyProbe = "() => !!(window.__CODEGEN__"
                    + " && typeof window.__CODEGEN__.getInfo === 'function'"
                    + " && window.__CODEGEN__.recorder"
                    + " && typeof window.__CODEGEN__.recorder.start === 'function'"
                    + " && typeof window.__CODEGEN_SET_HIGHLIGHT__ === 'function'"
                    + " && typeof window.__CODEGEN_SET_LOCATOR__ === 'function'"
                    + " && typeof window.__CODEGEN_SET_STATUS__ === 'function')";
            // URL 变化/导航后的即时补注：addInitScript 理论覆盖新文档，但 SPA 软导航、同页重定向、
            // 部分 iframe 时序下 recorder 仍可能丢失。监听 frameNavigated 后在后台线程自检并幂等补注。
            synchronized (NAV_LISTENERS) {
                if (NAV_LISTENERS.add(page)) {
                    AtomicInteger navSeq = NAV_SEQ.computeIfAbsent(page, p -> new AtomicInteger());
                    page.onFrameNavigated(ignored -> {
                        int eventSeq = navSeq.incrementAndGet();
                        REINJECT.execute(() -> {
                            // 连续导航时排队任务全部作废，只跑最后一次；最后一条会重新枚举当前 frames，
                            // 不会丢状态重推。执行期间又发生导航时新任务 seq 更大，仍会再跑一次。
                            if (navSeq.get() != eventSeq) return;
                            // 不持有导航回调传入的 frame 句柄：回调发生在驱动线程，等后台线程执行时
                            // 该 frame 可能已 detach/再次导航。这里只保留 page，重新枚举当前仍然有效的 frame。
                            if (page == null || page.isClosed()) return;
                            java.util.List<Frame> currentFrames;
                            try {
                                currentFrames = page.frames();
                            } catch (PlaywrightException e) {
                                log.trace("[codegen][inject] page frames unavailable after navigation: {}",
                                        e.getMessage());
                                return;
                            } catch (RuntimeException e) {
                                // Playwright 的 PageImpl.frames() 在 frame detach 竞态下会抛
                                // ArrayIndexOutOfBoundsException（非 PlaywrightException）。不能让它冲出
                                // 后台线程，否则 codegen-reinject 线程直接终止，后续导航全部失去补注。
                                log.debug("[codegen][inject] page frames enumeration failed after navigation"
                                                + " ({}): {}", e.getClass().getSimpleName(), e.getMessage());
                                return;
                            }
                            for (Frame frame : currentFrames) {
                                if (frame == null || frame.isDetached()) continue;
                                try {
                                    Object ok = frame.evaluate(readyProbe);
                                    if (!Boolean.TRUE.equals(ok)) {
                                        frame.evaluate(js);
                                        log.info("[codegen][inject] re-injected after navigation: {}", frame.url());
                                    }
                                    // 即使 addInitScript 已让脚本自动跑起来，新文档的 __CODEGEN_HL_ON__ / 状态条
                                    // 仍是初始值；这里无条件重推 Java 侧当前 pick status，恢复高亮与指示条。
                                    Consumer<Frame> after = NAV_AFTER_INJECT.get(page);
                                    if (after != null) {
                                        after.accept(frame);
                                    }
                                } catch (PlaywrightException e) {
                                    log.trace("[codegen][inject] driver frame unavailable after navigation ({}): {}",
                                            frame, e.getMessage());
                                } catch (Throwable e) {
                                    log.debug("[codegen][inject] navigation re-inject skipped ({}): {}",
                                            frame, e.getMessage());
                                }
                            }
                        });
                    });
                }
            }
            // 注入自检：evaluate 成功并不代表脚本真的跑起来了（例如旧对象仍在但 recorder/UI API 被破坏）。
            // 这些缺失会让拾取/录制/高亮静默失效，故在启动阶段就明确报出来。
            Object ready = page.evaluate(readyProbe);
            Object bridge = page.evaluate("() => typeof window.__codegenEvent");
            if (!Boolean.TRUE.equals(ready) || !"function".equals(bridge)) {
                log.warn("[codegen][inject] self-check failed: ready={}, bridgeType={} "
                        + "- pick/record/highlight may emit no events", ready, bridge);
            }
        } catch (Exception e) {
            CodegenQuiet.ignore("CodegenScriptInjector#inject", e);
        }
    }

    /**
     * 注入到整个浏览器上下文（<b>覆盖后续新建的弹窗 / 新标签页</b>）：addInitScript 在上下文级注册后，
     * 任意新建页（{@code context.onPage}）都会自动运行该脚本，无需逐页重注。
     */
    public static void inject(BrowserContext context) {
        String js = readScript();
        if (js.isEmpty()) return;
        try {
            CodegenQuiet.bounded("codegen-add-init-script:context", () -> context.addInitScript(js));
            log.info("[codegen][inject] codegen-inject.js injected into browser context (covers popups/new tabs)");
        } catch (Exception e) {
            CodegenQuiet.ignore("CodegenScriptInjector#injectContext", e);
        }
    }
}
