package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 新增公开 HAR 门面（{@link HarRecordingConfig} / {@link HarSanitizer}）的反射边界：
 * 公开签名不得出现 {@code com.microsoft.playwright.*} 类型（驱动对象只在内部转换）。
 */
public class HarApiBoundaryTest {

    private static final String PLAYWRIGHT_PACKAGE = "com.microsoft.playwright";

    private static void assertFrameworkType(Class<?> type, Object member) {
        Class<?> current = type;
        while (current.isArray()) {
            current = current.getComponentType();
        }
        assertFalse(member + " 泄漏 Playwright 类型: " + current.getName(),
                current.getName().startsWith(PLAYWRIGHT_PACKAGE));
    }

    private static void assertNoPlaywrightInPublicSignatures(Class<?> owner) {
        boolean hasPublicMember = false;
        for (Method method : owner.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            hasPublicMember = true;
            assertFrameworkType(method.getReturnType(), method);
            for (Class<?> parameter : method.getParameterTypes()) {
                assertFrameworkType(parameter, method);
            }
        }
        for (Constructor<?> constructor : owner.getDeclaredConstructors()) {
            if (!Modifier.isPublic(constructor.getModifiers())) {
                continue;
            }
            hasPublicMember = true;
            for (Class<?> parameter : constructor.getParameterTypes()) {
                assertFrameworkType(parameter, constructor);
            }
        }
        assertTrue(owner + " 必须有公开成员（防止扫描根/类名写错而空跑）", hasPublicMember);
    }

    @Test
    public void harFacadesDoNotLeakPlaywrightTypes() {
        assertNoPlaywrightInPublicSignatures(HarRecordingConfig.class);
        assertNoPlaywrightInPublicSignatures(HarSanitizer.class);
        assertNoPlaywrightInPublicSignatures(ScenarioHarRecorder.class);
    }
}
