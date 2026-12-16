package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.util.function.LongSupplier;

/**
 * 一个桥实例持有的审计限流器集合。
 *
 * <p>这两只限流器原先都是 {@code static final}：窗口是<b>进程级</b>的，于是同一 JVM 里
 * 第二个桥实例会继承第一个的配额状态，测试也只能靠 reset 钩子串行跑。把它们收进一个持有对象，
 * 由组合根（{@link McpServerRuntime}）创建并注入，窗口就跟着实例走。</p>
 *
 * <p>仍然保留 {@link #processWide()}：它是"没有组合根"的默认实例——直接喂帧的单元测试、
 * 以及老的静态入口都用它，行为与改造前一致（进程一份、可用钩子重置）。</p>
 */
public final class ProtocolLimiters {

    private static final ProtocolLimiters PROCESS_WIDE = new ProtocolLimiters(System::nanoTime);

    private final McpProtocol.AuditLimiter validation;
    private final McpProtocol.AuditLimiter outputFailure;
    private final McpProtocol.AuditLimiter outbound;

    /** 生产用：两只限流器都以 {@link System#nanoTime()} 为时钟，窗口从第一次拒绝起算。 */
    public ProtocolLimiters() {
        this(System::nanoTime);
    }

    /** 测试用：注入可控时钟，两个窗口同时可推进，不必靠 sleep 等真时间。 */
    ProtocolLimiters(LongSupplier clock) {
        this.validation = new McpProtocol.AuditLimiter(clock);
        this.outputFailure = new McpProtocol.AuditLimiter(clock);
        this.outbound = new McpProtocol.AuditLimiter(clock);
    }

    /** 进程内默认实例：供无组合根的入口（静态 {@code handle} 重载、测试夹具）使用。 */
    static ProtocolLimiters processWide() {
        return PROCESS_WIDE;
    }

    /** 校验拒绝（工具名/参数/schema/provider 缺失）的限流窗口。 */
    McpProtocol.AuditLimiter validation() {
        return validation;
    }

    /** 结果帧交付失败（预算拒绝、I/O 失败）的限流窗口。 */
    McpProtocol.AuditLimiter outputFailure() {
        return outputFailure;
    }

    /**
     * 网络层出站拦截（子资源、302、页面内 fetch）的限流窗口。
     *
     * <p>它跟实例走：一次被拦的请求属于"这个桥的这次会话"，而不是整台机器。</p>
     */
    McpProtocol.AuditLimiter outbound() {
        return outbound;
    }

    /** 测试钩子：把两个窗口的时钟一起换掉并清空计数。 */
    void useClock(LongSupplier clock) {
        validation.useClock(clock);
        outputFailure.useClock(clock);
        outbound.useClock(clock);
    }

    /** 测试钩子：清空两个窗口，时钟不动。 */
    void reset() {
        validation.reset();
        outputFailure.reset();
        outbound.reset();
    }
}