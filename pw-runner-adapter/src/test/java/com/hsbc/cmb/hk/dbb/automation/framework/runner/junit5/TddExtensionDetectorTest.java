package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import org.junit.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Method;

import static org.junit.Assert.assertTrue;

public class TddExtensionDetectorTest {

    @ExtendWith(TddLifecycleExtension.class)
    public static class OuterExplicit {
        public static class Inner {
            public void sample() {
            }
        }
    }

    @Test
    public void enclosingClassExtensionIsRecognizedForEnclosedTestClass() throws Exception {
        Class<?> inner = OuterExplicit.Inner.class;
        Method method = inner.getDeclaredMethod("sample");

        assertTrue(TddExtensionDetector.explicitlyDeclared(inner, method));
    }
}