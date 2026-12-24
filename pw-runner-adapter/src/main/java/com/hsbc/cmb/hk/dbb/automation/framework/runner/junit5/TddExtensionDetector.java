package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * 检测测试类/方法上是否显式声明了 {@link TddLifecycleExtension}（直接或通过组合注解）。
 *
 * <p>用于 {@link TddTestExecutionListener} 与扩展之间的分工：显式扩展保留参数摘要等更精细的
 * 后缀口径，自动监听器只接管完全没有声明扩展的用例，避免同一个 case 被双开。</p>
 */
final class TddExtensionDetector {

    private TddExtensionDetector() {
    }

    static boolean explicitlyDeclared(Class<?> testClass, Method method) {
        if (method != null && hasExtension(method, new HashSet<>())) {
            return true;
        }
        // JUnit 5 @Nested/内部测试类继承外层类声明的扩展，必须沿 enclosing class 链检查。
        for (Class<?> current = testClass; current != null && current != Object.class;
             current = current.getEnclosingClass()) {
            if (hasExtension(current, new HashSet<>())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasExtension(AnnotatedElement element, Set<Class<? extends Annotation>> visited) {
        if (element == null) {
            return false;
        }
        for (Annotation annotation : element.getAnnotations()) {
            if (annotation instanceof ExtendWith extendWith && containsTddExtension(extendWith)) {
                return true;
            }
            if (declaresExtension(annotation, visited)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresExtension(Annotation annotation, Set<Class<? extends Annotation>> visited) {
        Class<? extends Annotation> type = annotation.annotationType();
        if (!visited.add(type)) {
            return false;
        }
        ExtendWith direct = type.getAnnotation(ExtendWith.class);
        if (direct != null && containsTddExtension(direct)) {
            return true;
        }
        // 组合注解：@ExtendWith 可能挂在自定义注解的元注解上，继续向下展开。
        for (Annotation meta : type.getAnnotations()) {
            if (meta.annotationType().getName().startsWith("java.lang.annotation.")) {
                continue;
            }
            if (declaresExtension(meta, visited)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsTddExtension(ExtendWith extendWith) {
        for (Class<?> extension : extendWith.value()) {
            if (TddLifecycleExtension.class.equals(extension)) {
                return true;
            }
        }
        return false;
    }
}