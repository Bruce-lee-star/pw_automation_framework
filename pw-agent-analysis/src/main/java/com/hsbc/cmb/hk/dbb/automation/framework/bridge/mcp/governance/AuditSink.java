package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;

/** 治理审计 sink；实现绝不能写协议 stdout。 */
public interface AuditSink extends AutoCloseable {

    void write(ToolCallAuditEvent event) throws IOException;

    /**
     * 同步写并等待落盘确认；默认与 {@link #write} 相同。
     *
     * <p>异步实现必须覆盖此方法：执行前的意图审计依赖它把 I/O 失败传回调用方。</p>
     */
    default void writeSync(ToolCallAuditEvent event) throws IOException {
        write(event);
    }

    /**
     * 已确认无法落盘的事件数；0 表示当前实现没有可观测的丢事件。
     *
     * <p>治理器在每次执行前读它：只要出现缺口就 fail-closed，避免“丢了一条审计但继续放行”。
     * 离线报告里的同名缺口由 intent/result 配对推出，两者是同一风险的两个观测面。</p>
     */
    default long lostEvents() {
        return 0L;
    }

    @Override
    default void close() throws IOException {
        // no-op by default
    }
}
