package com.hsbc.cmb.hk.dbb.automation.framework.runner.testng;

import org.testng.annotations.Listeners;

/**
 * TestNG TDD 零注解基类：{@link Listeners} 是 {@code @Inherited}，子类只需写标准 TestNG
 * {@code @Test}，run 级与 case 级监听器随基类注解自动注册。
 */
@Listeners({TestNgRunListener.class, TestNgLifecycleListener.class})
public abstract class PwTddTestNgBase {
}