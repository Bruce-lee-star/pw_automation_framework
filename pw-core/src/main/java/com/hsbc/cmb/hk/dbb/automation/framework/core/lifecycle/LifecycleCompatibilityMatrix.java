package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * L2 生命周期的引擎 × 场景兼容性矩阵（评审 #91）。
 *
 * <p>矩阵是<b>可查询的事实表</b>，不是愿望清单：每个单元格的 support 都对应适配器的实际实现，
 * 并由 {@code LifecycleCompatibilityMatrixTest} / 各引擎适配器测试钉住，避免文档与实现漂移。
 * 它只描述 L2 契约层面「能否把该场景正确绑定为一条用例」，不承诺 runner 自身的调度能力
 * （例如并行仍需 runner 侧开启；API 失败指被测接口异常被归类为用例 FAILURE/ERROR 而非让框架崩溃）。</p>
 *
 * <p>放在 pw-core 而非任一适配器：矩阵是各引擎共享的中立契约，不引入 JUnit / TestNG / Cucumber 依赖。</p>
 */
public final class LifecycleCompatibilityMatrix {

    /** 接入 L2 的引擎；标识串与各适配器对外暴露的 ENGINE 常量一致。 */
    public enum Engine {
        JUNIT4("JUNIT4"),
        JUNIT5("JUNIT5"),
        TESTNG("TESTNG"),
        CUCUMBER("CUCUMBER"),
        /** 通用 FrameworkListener 桥接路（非具体 runner）：无引擎适配器时上报该标识。 */
        GENERIC("GENERIC");

        private final String id;

        Engine(String id) {
            this.id = id;
        }

        /** 报告 caseEngine 使用的标识，与各适配器 {@code ENGINE} 常量同值。 */
        public String id() {
            return id;
        }
    }

    /** 需要声明兼容性的用例场景。 */
    public enum Scenario {
        /** 参数化：同一方法多组参数各自得到稳定、可区分的逻辑键。 */
        PARAMETERIZED,
        /** 并行：多线程同时执行时 L2 按线程隔离活跃用例，信号不串线。 */
        PARALLEL,
        /** 重试：同一逻辑用例再次尝试时发 retried 信号（attempt 从 2 起）。 */
        RETRY,
        /** API 失败：被测接口异常被归类为 FAILURE / ERROR 并发 failure 信号。 */
        API_FAILURE
    }

    /** 支持级别。 */
    public enum Support {
        /** L2 与适配器已实现并有测试覆盖。 */
        SUPPORTED,
        /** 引擎侧无对应 SPI，框架不模拟、不误报重试等信号。 */
        NOT_SUPPORTED,
        /** L2 已就绪但需 runner 侧额外配置才生效。 */
        LIMITED
    }

    /** 单个单元格：引擎 × 场景的支持级别与判定依据。 */
    public record Cell(Engine engine, Scenario scenario, Support support, String note) {
        public Cell {
            Objects.requireNonNull(engine, "engine");
            Objects.requireNonNull(scenario, "scenario");
            Objects.requireNonNull(support, "support");
            Objects.requireNonNull(note, "note");
        }
    }

    private static final Map<Engine, Map<Scenario, Cell>> TABLE = build();

    private LifecycleCompatibilityMatrix() {
    }

    private static Map<Engine, Map<Scenario, Cell>> build() {
        Map<Engine, Map<Scenario, Cell>> table = new EnumMap<>(Engine.class);
        table.put(Engine.JUNIT4, cells(
                cell(Engine.JUNIT4, Scenario.PARAMETERIZED, Support.SUPPORTED,
                        "@Rule 取 Description.getMethodName()，JUnit4 Parameterized 的方法名已含 [i] 参数后缀"),
                cell(Engine.JUNIT4, Scenario.PARALLEL, Support.LIMITED,
                        "L2 以 ThreadLocal 隔离活跃用例；并行需 JUnit4 runner 侧启用"),
                cell(Engine.JUNIT4, Scenario.RETRY, Support.NOT_SUPPORTED,
                        "JUnit4 无重试 SPI，规则不发 retried 信号；同逻辑用例重跑由 runner 外部编排"),
                cell(Engine.JUNIT4, Scenario.API_FAILURE, Support.SUPPORTED,
                        "AssertionError→FAILURE、其他 Throwable→ERROR，均经 LifecycleDispatcher.failure 发信号")));
        table.put(Engine.JUNIT5, cells(
                cell(Engine.JUNIT5, Scenario.PARAMETERIZED, Support.SUPPORTED,
                        "Extension 从 ReflectiveInvocationContext.getArguments() 生成稳定参数后缀"),
                cell(Engine.JUNIT5, Scenario.PARALLEL, Support.LIMITED,
                        "L2 以 ThreadLocal 隔离活跃用例；并行需 JUnit Platform 侧启用"),
                cell(Engine.JUNIT5, Scenario.RETRY, Support.NOT_SUPPORTED,
                        "JUnit5 无内置重试扩展，Extension 不发 retried 信号"),
                cell(Engine.JUNIT5, Scenario.API_FAILURE, Support.SUPPORTED,
                        "AssertionError→FAILURE、TestAborted→SKIPPED、其他 Throwable→ERROR")));
        table.put(Engine.TESTNG, cells(
                cell(Engine.TESTNG, Scenario.PARAMETERIZED, Support.SUPPORTED,
                        "Listener 从 ITestResult.getParameters() 生成稳定参数后缀，数据提供者多行不误判为重试"),
                cell(Engine.TESTNG, Scenario.PARALLEL, Support.LIMITED,
                        "L2 以 ThreadLocal 隔离活跃用例；并行需 TestNG suite 的 parallel 配置"),
                cell(Engine.TESTNG, Scenario.RETRY, Support.SUPPORTED,
                        "AttemptState 以 attemptKey 计次，attempt>1 且有上次失败时发 retried 信号"),
                cell(Engine.TESTNG, Scenario.API_FAILURE, Support.SUPPORTED,
                        "onTestFailure 发 failure 信号，失败与跳过分别归类不混同")));
        table.put(Engine.CUCUMBER, cells(
                cell(Engine.CUCUMBER, Scenario.PARAMETERIZED, Support.SUPPORTED,
                        "Scenario Outline 以 outlineKey + exampleRowNumber 区分各行，逻辑键稳定"),
                cell(Engine.CUCUMBER, Scenario.PARALLEL, Support.LIMITED,
                        "L2 以 ThreadLocal 隔离；Cucumber 并行由 runner / cucumber-junit-platform-engine 侧配置"),
                cell(Engine.CUCUMBER, Scenario.RETRY, Support.NOT_SUPPORTED,
                        "Cucumber 无重试语义，插件不模拟 retried；避免把重跑误记为新用例"),
                cell(Engine.CUCUMBER, Scenario.API_FAILURE, Support.SUPPORTED,
                        "PwReportPlugin 经 ReportBus 直接驱动 finish/failure，失败步骤落 verdict 不泄漏上下文")));
        table.put(Engine.GENERIC, cells(
                cell(Engine.GENERIC, Scenario.PARAMETERIZED, Support.NOT_SUPPORTED,
                        "FrameworkListener 只提供场景名，无参数信息，通用桥不伪造参数后缀"),
                cell(Engine.GENERIC, Scenario.PARALLEL, Support.LIMITED,
                        "L2 以 ThreadLocal 隔离；并行取决于上层 FrameworkListener 的调度方式"),
                cell(Engine.GENERIC, Scenario.RETRY, Support.NOT_SUPPORTED,
                        "通用桥无重试信号，重跑仍由 runner 外部编排"),
                cell(Engine.GENERIC, Scenario.API_FAILURE, Support.SUPPORTED,
                        "onFailure / afterScenario(failed) 驱动 L2 finish FAILURE 与证据，不改变被测结果")));
        return table;
    }

    private static Cell cell(Engine engine, Scenario scenario, Support support, String note) {
        return new Cell(engine, scenario, support, note);
    }

    private static Map<Scenario, Cell> cells(Cell... cells) {
        Map<Scenario, Cell> row = new EnumMap<>(Scenario.class);
        for (Cell c : cells) {
            row.put(c.scenario(), c);
        }
        return Collections.unmodifiableMap(row);
    }

    /** 查询单元格；矩阵恒为全填满，返回值不为 null。 */
    public static Cell cell(Engine engine, Scenario scenario) {
        Map<Scenario, Cell> row = TABLE.get(Objects.requireNonNull(engine, "engine"));
        Cell cell = row.get(Objects.requireNonNull(scenario, "scenario"));
        if (cell == null) {
            throw new IllegalStateException("compatibility matrix cell missing: " + engine + "/" + scenario);
        }
        return cell;
    }

    /** 指定引擎 × 场景的支持级别。 */
    public static Support support(Engine engine, Scenario scenario) {
        return cell(engine, scenario).support();
    }

    /** 是否可直接使用（LIMITED 需在 runner 侧开启，故不计入）。 */
    public static boolean isSupported(Engine engine, Scenario scenario) {
        return support(engine, scenario) == Support.SUPPORTED;
    }

    /** 只读视图：全部 16 个单元格，顺序按引擎、场景枚举声明序。 */
    public static List<Cell> cells() {
        return TABLE.values().stream()
                .flatMap(row -> row.values().stream())
                .toList();
    }
}
