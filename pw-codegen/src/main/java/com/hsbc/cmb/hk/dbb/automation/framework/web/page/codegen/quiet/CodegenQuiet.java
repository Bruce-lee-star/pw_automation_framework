package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.quiet;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.CloseGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * V3 best-effort 通信/UI 链路的"静默忽略"工具：这些异常是面板/UI 抖动导致的非致命失败，
 * 记 debug 即可，绝不能上抛拖垮拾取主循环。
 */
public final class CodegenQuiet {

    private static final Logger log = LoggerFactory.getLogger(CodegenQuiet.class);

    private CodegenQuiet() {}

    public static void ignore(String where, Throwable t) {
        log.debug("[codegen][quiet] {} ignored: {}", where, t.getMessage());
    }

    /**
     * 启动期 Playwright NO_TIMEOUT 调用（{@code exposeBinding} / {@code addInitScript}）的有界执行。
     *
     * <p>这些调用失败时一律 best-effort 降级（原有 try/catch 语义），但驱动卡住时原先会无限挂起；
     * 这里复用关闭看门狗的 daemon + join + interrupt 原语，超时只 warn，不记 Shutdown 失败计数
     * （codegen 初始化不属于收尾流程），也不阻断拾取主循环。
     *
     * @return true = 限内结束（含动作内部抛异常，已有日志）；false = 超时放弃
     */
    public static boolean bounded(String where, Runnable action) {
        CloseGuard.Result result = CloseGuard.runBoundedCapture(where, action,
                CloseGuard.CODEGEN_SETUP_LIMIT_MS, false);
        if (!result.completed()) {
            log.warn("[codegen][quiet] {} exceeded {}ms (Playwright NO_TIMEOUT call abandoned)",
                    where, CloseGuard.CODEGEN_SETUP_LIMIT_MS);
            return false;
        }
        return true;
    }
}
