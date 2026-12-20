package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import org.junit.runner.Description;
import org.junit.runner.notification.RunListener;

/**
 * JUnit4 run 级薄适配器：把测试计划的开始/结束翻译成 L2 run 契约。
 *
 * <p>注册：{@code JUnitCore.addListener(new TddRunListener())} 或 Surefire 的
 * {@code listener} 配置。与 {@link TddLifecycleRule} 配合即可生成单轮聚合报告。</p>
 */
public final class TddRunListener extends RunListener {

    @Override
    public void testRunStarted(Description description) {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, TddLifecycleRule.ENGINE);
    }

    @Override
    public void testRunFinished(org.junit.runner.Result result) {
        LifecycleRunDispatcher.finishRun();
    }
}
