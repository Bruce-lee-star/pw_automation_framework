package com.hsbc.cmb.hk.dbb.automation.framework.api.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate.StateResolver;

/**
 * 把迁移证据的 occurrence 计数收口到框架用例边界的 {@link StateResolver}。
 *
 * <p>经 SPI 自动发现，无需业务装配：{@code LifecycleDispatcher.begin/finish} 在用例前后调用
 * {@code CleanStateRegistry.resetAll()}，本解析器据此清掉当前线程的调用序号，使重试与重复执行
 * 都从 0 重新编号。计数不是业务共享态，不参与脏状态断言，因此不覆盖 {@code isDirty()}。</p>
 */
public final class ApiEvidenceOccurrenceResolver implements StateResolver {

    @Override
    public String name() {
        return "api.evidenceOccurrence";
    }

    @Override
    public void reset() {
        ApiEvidenceEmitter.resetOccurrences();
    }
}
