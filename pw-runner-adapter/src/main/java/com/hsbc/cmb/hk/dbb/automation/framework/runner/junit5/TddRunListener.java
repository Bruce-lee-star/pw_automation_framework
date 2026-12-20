package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/**
 * JUnit5 run 级薄适配器：由 JUnit Platform 的 Session 边界驱动 L2 run 契约。
 *
 * <p>通过 {@code META-INF/services/org.junit.platform.launcher.LauncherSessionListener} 自动注册；
 * 与 {@link TddLifecycleExtension} 配合即可生成单轮聚合报告。</p>
 */
public final class TddRunListener implements LauncherSessionListener {

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        LifecycleRunDispatcher.startRun(CaseKind.TDD, TddLifecycleExtension.ENGINE);
    }

    @Override
    public void launcherSessionClosed(LauncherSession session) {
        LifecycleRunDispatcher.finishRun();
    }
}
