package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.InitializationError;
import org.junit.runner.notification.RunNotifier;

/**
 * JUnit4 TDD 自动装配 Runner：在整类执行边界驱动 run 级生命周期，
 * 业务通过继承 {@link PwTddJUnit4Base} 即可零注解获得 run 级与 case 级生命周期。
 */
public final class PwTddJUnit4Runner extends BlockJUnit4ClassRunner {

    public PwTddJUnit4Runner(Class<?> testClass) throws InitializationError {
        super(testClass);
    }

    @Override
    public void run(RunNotifier notifier) {
        // JUnitCore 在调用 runner.run 之前就发出 testRunStarted，后挂 RunListener 会漏掉开跑事件；
        // 因此由 Runner 自己在整类边界直接驱动 run 生命周期，与外部 Surefire listener 可安全嵌套。
        LifecycleRunDispatcher.startRun(CaseKind.TDD, TddLifecycleRule.ENGINE);
        try {
            super.run(notifier);
        } finally {
            LifecycleRunDispatcher.finishRun();
        }
    }
}