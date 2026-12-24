package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4;

import org.junit.Rule;
import org.junit.runner.RunWith;

/**
 * JUnit4 TDD 零注解基类：继承本类的测试只需写标准 JUnit4 {@code @Test}，
 * run 级监听器由 {@link PwTddJUnit4Runner} 自动挂载，case 级生命周期由继承的
 * {@link TddLifecycleRule} 规则驱动。
 */
@RunWith(PwTddJUnit4Runner.class)
public abstract class PwTddJUnit4Base {

    /** 继承给子类的 case 级生命周期规则；JUnit4 要求 public 字段。 */
    @Rule
    public final TddLifecycleRule pwTddLifecycle = new TddLifecycleRule();
}