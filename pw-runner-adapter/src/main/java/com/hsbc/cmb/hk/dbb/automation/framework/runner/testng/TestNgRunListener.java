package com.hsbc.cmb.hk.dbb.automation.framework.runner.testng;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import org.testng.ISuite;
import org.testng.ISuiteListener;

/**
 * TestNG run 级薄适配器：用 Suite 边界驱动 L2 run 契约。
 *
 * <p>注册：与 {@link TestNgLifecycleListener} 一起通过 {@code @Listeners} 或 TestNG XML 声明。</p>
 */
public final class TestNgRunListener implements ISuiteListener {

    @Override
    public void onStart(ISuite suite) {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, TestNgLifecycleListener.ENGINE);
    }

    @Override
    public void onFinish(ISuite suite) {
        LifecycleRunDispatcher.finishRun();
        TestNgLifecycleListener.clearAllRuntimeState();
    }
}
