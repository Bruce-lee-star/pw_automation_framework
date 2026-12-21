package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WebAuthn / 客户端证书新增类型的公开签名边界：任何公开方法或构造器都不得出现
 * {@code com.microsoft.playwright.*} 类型（驱动对象只允许在 PlaywrightContextManager 内部转换）。
 */
public class SecurityContextApiBoundaryTest {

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
    public void newSecurityTypesDoNotLeakPlaywrightTypes() {
        for (Class<?> owner : new Class<?>[]{
                SecretValue.class,
                ClientCertificateSpec.class,
                ClientCertificateManager.class,
                WebAuthnCredentialSpec.class,
                WebAuthnCredentialView.class,
                WebAuthnCredentialsManager.class,
                WebAuthn.class,
                WebAuthn.Scenario.class}) {
            assertNoPlaywrightInPublicSignatures(owner);
        }
    }
}
