package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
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
     * 参数化用例的稳定参数标识：只取参数的 {@code toString()}，不含时间戳 / 随机值；
     * 与 JUnit4 / TestNG 的参数后缀口径一致，供逻辑键跨轮配对。无参数返回空列表。
     */
    private static List<String> parameterSuffix(List<Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return List.of();
        }
        return arguments.stream()
                .map(arg -> arg == null ? "null" : String.valueOf(arg))
                .toList();
    }

    /**
     * TestTemplate 每次调用在 JUnit UniqueId 中带确定的 {@code test-template-invocation:#N}，
     * 用它做后缀即可稳定区分参数化 / 重复调用，且不会把原始参数值写入逻辑键。
     * 拿不到 UniqueId 时退回参数后缀，保证手工调用和旧契约仍然可用。
     */
    private static List<String> templateSuffix(ExtensionContext extensionContext,
                                               ReflectiveInvocationContext<Method> invocationContext) {
        Matcher matcher = TEMPLATE_INVOCATION.matcher(extensionContext.getUniqueId());
        if (matcher.find()) {
            return List.of("invocation-" + matcher.group(1));
        }
        return parameterSuffix(invocationContext.getArguments());
    }

    private static final Pattern TEMPLATE_INVOCATION =
            Pattern.compile("test-template-invocation:#(\\d+)");
}
