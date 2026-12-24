package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.TestTag;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JUnit5 TDD 自动 case 监听器：经 JUnit Platform {@code ServiceLoader} 自动发现，业务无需
 * {@link org.junit.jupiter.api.extension.ExtendWith}。
 *
 * <p>与 {@link TddLifecycleExtension} 的分工：显式声明了该扩展的测试仍由扩展负责（保留参数
 * 摘要后缀）；未声明扩展的用例由本监听器在 {@code executionStarted/Finished} 边界驱动 L2。
 * 同进程并发执行时按 uniqueId 隔离句柄，互不干扰。</p>
 */
public final class TddTestExecutionListener implements TestExecutionListener {

    private static final Pattern TEMPLATE_INVOCATION =
            Pattern.compile("test-template-invocation:#(\\d+)");

    private static final Logger LOGGER = LoggerFactory.getLogger(TddTestExecutionListener.class);

    /** 本监听器正在管理的 uniqueId；扩展看到后让位，避免重复 begin/finish。 */
    private static final Map<String, Boolean> MANAGED = new ConcurrentHashMap<>();

    private final Map<String, Started> active = new ConcurrentHashMap<>();

    @Override
    public void executionStarted(TestIdentifier identifier) {
        if (identifier == null || !identifier.isTest()) {
            return;
        }
        MethodSource source = methodSource(identifier);
        if (source == null) {
            return;
        }
        String className = source.getClassName();
        String methodName = source.getMethodName();
        if (className == null || className.isBlank() || methodName == null || methodName.isBlank()) {
            return;
        }
        Method method = resolveMethod(source, className, methodName);
        Class<?> testClass = source.getJavaClass();
        if (TddExtensionDetector.explicitlyDeclared(testClass, method)) {
            return;
        }

        String uniqueId = identifier.getUniqueId();
        String suffix = templateSuffix(uniqueId);
        List<String> tags = identifier.getTags().stream()
                .map(TestTag::getName)
                .filter(tag -> tag != null && !tag.isBlank())
                .toList();
        CaseIdentity identity = CaseIdentity.tdd(TddLifecycleExtension.ENGINE,
                className, methodName, suffix, tags);
        MANAGED.put(uniqueId, Boolean.TRUE);
        CaseHandle handle = LifecycleDispatcher.begin(identity);
        active.put(uniqueId, new Started(handle, FrameworkClock.nanoTime()));
    }

    @Override
    public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
        if (identifier == null) {
            return;
        }
        String uniqueId = identifier.getUniqueId();
        Started started = active.remove(uniqueId);
        if (started == null) {
            return;
        }
        try {
            TestResult outcome = TestResult.SUCCESS;
            Throwable error = result == null ? null : result.getThrowable().orElse(null);
            if (result != null) {
                switch (result.getStatus()) {
                    case SUCCESSFUL -> outcome = TestResult.SUCCESS;
                    case ABORTED -> {
                        outcome = TestResult.SKIPPED;
                        LifecycleDispatcher.skipped(started.handle(), error);
                    }
                    case FAILED -> {
                        outcome = error instanceof AssertionError ? TestResult.FAILURE : TestResult.ERROR;
                        LifecycleDispatcher.failure(started.handle(), error);
                    }
                    default -> outcome = TestResult.UNKNOWN;
                }
            }
            long durationMs = (FrameworkClock.nanoTime() - started.startedNanos()) / 1_000_000L;
            LifecycleDispatcher.finish(started.handle(), outcome, error, durationMs);
        } finally {
            MANAGED.remove(uniqueId);
        }
    }

    /** 供 {@link TddLifecycleExtension} 在显式扩展与新自动监听器同时存在时让位。 */
    static boolean isManaging(String uniqueId) {
        return uniqueId != null && MANAGED.containsKey(uniqueId);
    }

    /** 仅供测试复位监听器静态登记；生产代码不得调用。 */
    public static void resetForTest() {
        MANAGED.clear();
    }

    private static MethodSource methodSource(TestIdentifier identifier) {
        TestSource source = identifier.getSource().orElse(null);
        return source instanceof MethodSource methodSource ? methodSource : null;
    }

    private static Method resolveMethod(MethodSource source, String className, String methodName) {
        Class<?> javaClass = source.getJavaClass();
        if (javaClass != null) {
            for (Method candidate : javaClass.getDeclaredMethods()) {
                if (candidate.getName().equals(methodName)) {
                    return candidate;
                }
            }
        }
        // 兜底：按类名加载，避免 source 未携带 Class 时漏判显式扩展。
        try {
            Class<?> loaded = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
            for (Method candidate : loaded.getDeclaredMethods()) {
                if (candidate.getName().equals(methodName)) {
                    return candidate;
                }
            }
        } catch (ClassNotFoundException | LinkageError e) {
            // 识别不到显式扩展时仍继续走自动监听器，不让元数据读取失败影响用例执行。
            LOGGER.debug("Cannot load test class {} for extension detection: {}", className, e.toString());
        }
        return null;
    }

    private static String templateSuffix(String uniqueId) {
        if (uniqueId == null) {
            return null;
        }
        Matcher matcher = TEMPLATE_INVOCATION.matcher(uniqueId);
        return matcher.find() ? "invocation-" + matcher.group(1) : null;
    }

    private record Started(CaseHandle handle, long startedNanos) {
    }
}