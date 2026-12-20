package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.junit.AssumptionViolatedException;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

import java.util.List;

/**
 * JUnit4 TDD 用例的 L1 薄适配器：只决定「何时调 L2 契约」，不含任何报告 / 证据逻辑。
 *
 * <p>用法：业务测试类里声明 {@code @Rule public TddLifecycleRule lifecycle = new TddLifecycleRule();}。
 * 每个测试方法开始 {@link LifecycleDispatcher#begin}，结束 {@link LifecycleDispatcher#finish}；
 * caseId / kind(TDD) / engine(JUNIT4) 全部由 L2 的 {@link CaseIdentity#tdd} 统一生成，
 * 与 BDD、其他引擎同口径（对拍一致）。断言失败记 FAILURE，其他异常记 ERROR。</p>
 *
 * <p>本类只依赖 L2（{@code core.lifecycle}）与 JUnit4 的 {@link TestRule} SPI；
 * 报告 / 上下文绑定由 L2 统一完成，L2 零改动。</p>
 */
public final class TddLifecycleRule implements TestRule {

    /** 引擎标识，进入报告 caseEngine；对拍时以本常量为 JUnit4 路身份。 */
    public static final String ENGINE = "JUNIT4";

    @Override
    public Statement apply(Statement base, Description description) {
        return new Statement() {
            @Override
            public void evaluate() throws Throwable {
                String className = description.getClassName();
                String methodName = description.getMethodName();
                // 套件级 Description（无方法名）不驱动用例生命周期，避免 begin/finish 落不到具体 case。
                if (className == null || className.isBlank()
                        || methodName == null || methodName.isBlank()) {
                    base.evaluate();
                    return;
                }
                CaseIdentity identity = CaseIdentity.tdd(ENGINE, className, methodName, null, List.of());
                CaseHandle handle = LifecycleDispatcher.begin(identity);
                long started = FrameworkClock.nanoTime();
                TestResult result = TestResult.SUCCESS;
                Throwable failure = null;
                try {
                    base.evaluate();
                } catch (AssertionError assertion) {
                    result = TestResult.FAILURE;
                    failure = assertion;
                    // 在捕获当刻发失败事件（L2 仅通知消费层，不改变本方法既有分类与重抛语义）。
                    LifecycleDispatcher.failure(handle, assertion);
                    throw assertion;
                } catch (AssumptionViolatedException skipped) {
                    // JUnit 把 AssumptionViolated 当 skipped；报告不能把跳过记成 ERROR。
                    result = TestResult.SKIPPED;
                    failure = skipped;
                    LifecycleDispatcher.skipped(handle, skipped);
                    throw skipped;
                } catch (Throwable t) {
                    result = TestResult.ERROR;
                    failure = t;
                    LifecycleDispatcher.failure(handle, t);
                    throw t;
                } finally {
                    long durationMs = (FrameworkClock.nanoTime() - started) / 1_000_000L;
                    LifecycleDispatcher.finish(handle, result, failure, durationMs);
                }
            }
        };
    }
}
