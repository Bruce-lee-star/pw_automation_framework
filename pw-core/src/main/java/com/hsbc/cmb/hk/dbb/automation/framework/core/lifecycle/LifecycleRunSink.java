package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

/**
 * run 级生命周期消费端口：由 L3 报告层实现，核心不认识报告类型。
 *
 * <p>与用例级 {@link LifecycleEventSink} 对称；默认空实现保证没有报告模块时适配器仍可运行。</p>
 */
public interface LifecycleRunSink {

    /** 一轮测试开始；kind/engine 由首个进入的引擎声明。 */
    default void runStarted(CaseKind kind, String engine) {
    }

    /**
     * 嵌套 run 提升为更具体的实际引擎身份（如 JUnit Platform 内的 Cucumber engine）。
     * 默认 no-op；实现方应只更新身份，不得重复开跑。
     */
    default void runIdentityChanged(CaseKind kind, String engine) {
    }

    /** 一轮测试结束；只在嵌套/混合引擎的最外层退出时调用一次。 */
    default void runFinished() {
    }
}
