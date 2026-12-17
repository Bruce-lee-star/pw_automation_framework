package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

/**
 * 用例范式——L2 的一等公民，与测试引擎正交。
 *
 * <p>BDD 由 Gherkin 场景驱动；TDD 由测试方法驱动。报告来源必须同时记录
 * {@code kind} 与 {@code engine}，不得再把两者混在一个 {@code source} 字段里。</p>
 */
public enum CaseKind {
    BDD,
    TDD
}
