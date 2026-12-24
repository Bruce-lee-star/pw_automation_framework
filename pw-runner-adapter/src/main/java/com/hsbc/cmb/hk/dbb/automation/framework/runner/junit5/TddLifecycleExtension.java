package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdGenerator;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;

import java.lang.reflect.Method;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JUnit5 TDD 用例的 L1 薄适配器：只决定「何时调 L2 契约」，不含任何报告 / 证据逻辑。
 *
 * <p>用法：业务测试类上 {@code @ExtendWith(TddLifecycleExtension.class)}。用
 * {@link InvocationInterceptor#interceptTestMethod} 与 {@link InvocationInterceptor#interceptTestTemplateMethod}
 * 包住每个方法 / TestTemplate 调用：进入时 {@link LifecycleDispatcher#begin}，
 * 退出时 {@link LifecycleDispatcher#finish}；结束瞬间的 {@code result/error} 由本类统一判定。
 * 断言/其他异常按 FAILURE / ERROR 归类并同步发失败事件；{@link TestAbortedException}（JUnit5 的跳过）
 * 记 SKIPPED 并发跳过事件。caseId / kind(TDD) / engine(JUNIT5) 由 L2 的 {@link CaseIdentity#tdd} 生成，
 * 与 JUnit4 / TestNG / BDD 同口径（对拍一致）。</p>
 *
 * <p>本类只依赖 L2（{@code core.lifecycle}）与 JUnit5 的 {@link InvocationInterceptor} SPI；
 * JUnit5 依赖为 provided，不向业务传递、不绑定 API 核心。@RetryingTest 的每次重跑会再次进入
 * interceptTestMethod，作为独立 begin/finish 生命周期自然产出 attempt 序列，无需本类计数。</p>
 */
public final class TddLifecycleExtension implements InvocationInterceptor {

    /** 引擎标识，进入报告 caseEngine；对拍时以本常量为 JUnit5 路身份。 */
    public static final String ENGINE = "JUNIT5";

    /**
     * 普通 {@code @Test} 方法：沿用现有参数后缀口径。
     */
    @Override
    public void interceptTestMethod(Invocation<Void> invocation,
                                    ReflectiveInvocationContext<Method> invocationContext,
                                    ExtensionContext extensionContext) throws Throwable {
        runWithLifecycle(invocation, invocationContext, extensionContext,
                parameterSuffix(invocationContext.getArguments()));
    }

    /**
     * {@code @ParameterizedTest} / {@code @RepeatedTest} 走 JUnit 的 TestTemplate 调用链，
     * Jupiter 不会转调 {@link #interceptTestMethod}，必须单独拦截，否则证据落入匿名桶。
     */
    @Override
    public void interceptTestTemplateMethod(Invocation<Void> invocation,
                                            ReflectiveInvocationContext<Method> invocationContext,
                                            ExtensionContext extensionContext) throws Throwable {
        runWithLifecycle(invocation, invocationContext, extensionContext,
                templateSuffix(extensionContext, invocationContext));
    }

    private <T> T runWithLifecycle(Invocation<T> invocation,
                                   ReflectiveInvocationContext<Method> invocationContext,
                                   ExtensionContext extensionContext,
                                   List<String> suffixParts) throws Throwable {
        if (TddTestExecutionListener.isManaging(extensionContext.getUniqueId())) {
            return invocation.proceed();
        }
        Method method = invocationContext.getExecutable();
        String className = invocationContext.getTargetClass() == null
                ? extensionContext.getRequiredTestClass().getName()
                : invocationContext.getTargetClass().getName();
        String methodName = method == null ? null : method.getName();
        if (className.isBlank() || methodName == null || methodName.isBlank()) {
            return invocation.proceed();
        }

        List<String> tags = List.copyOf(extensionContext.getTags());
        CaseIdentity identity = CaseIdentity.tdd(ENGINE, className, methodName,
                suffixParts.isEmpty() ? null : String.join("-", suffixParts), tags);
        CaseHandle handle = LifecycleDispatcher.begin(identity);
        long started = FrameworkClock.nanoTime();
        TestResult result = TestResult.SUCCESS;
        Throwable failure = null;
        try {
            return invocation.proceed();
        } catch (TestAbortedException aborted) {
            result = TestResult.SKIPPED;
            failure = aborted;
            LifecycleDispatcher.skipped(handle, aborted);
            throw aborted;
        } catch (AssertionError assertion) {
            result = TestResult.FAILURE;
            failure = assertion;
            LifecycleDispatcher.failure(handle, assertion);
            throw assertion;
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

    /**
     * 参数化用例的稳定后缀：核心层按位置编码后做摘要，原始参数值（账号 / token / 请求体）
     * 不进入 logicalCaseKey；无参数返回空列表。
     */
    private static List<String> parameterSuffix(List<Object> arguments) {
        String suffix = CaseIdGenerator.stableParameterSuffix(arguments);
        return suffix.isEmpty() ? List.of() : List.of(suffix);
    }

    /**
     * TestTemplate 后缀 = invocation 序号 + 参数结构摘要。
     *
     * <p>单用 invocation 序号时，参数源增删行 / 调整顺序会让跨轮配对错位；单用参数摘要时，
     * 相同参数的重复行会碰撞。两段组合既保留调用位置，又对参数源变化敏感，且原值只进摘要。</p>
     */
    private static List<String> templateSuffix(ExtensionContext extensionContext,
                                               ReflectiveInvocationContext<Method> invocationContext) {
        List<String> parts = new java.util.ArrayList<>();
        Matcher matcher = TEMPLATE_INVOCATION.matcher(extensionContext.getUniqueId());
        if (matcher.find()) {
            parts.add("invocation-" + matcher.group(1));
        }
        parts.addAll(parameterSuffix(invocationContext.getArguments()));
        return parts;
    }

    private static final Pattern TEMPLATE_INVOCATION =
            Pattern.compile("test-template-invocation:#(\\d+)");
}
