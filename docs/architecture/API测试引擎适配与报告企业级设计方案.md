# API 测试引擎适配与报告企业级设计方案

> 本文是 `API迁移信息比对与报告设计方案.md`（v2）的**增补与收敛**，不替代它。
> v2 已落地的采集 → 快照 → 比对 → 报告主链保持不变；本文解决 v2 未覆盖的三件事：
> 1. 纯 API 测试（非 Cucumber）如何进入同一条报告链；
> 2. 多测试引擎（JUnit4 / JUnit5 / TestNG / Cucumber）与两种范式（TDD / BDD）如何统一；
> 3. 报告如何按"每轮结果 / 比对内容 / 忽略字段"三视角呈现，并收紧 status code 判定。
>
> 所有结论均按源码核对，不依赖注释、Javadoc 或旧版文档描述。文末给出逐项代码锚点。

---

## 0. 结论摘要

企业级设计不是"给每个引擎写一个监听器"，而是**统一引擎与报告之间的生命周期契约**：

- **一个引擎无关的生命周期核心**（`L2`）：case 身份唯一来源、`CaseKind{BDD,TDD}` 一等公民、幂等/并发/降级护栏；
- **三个薄引擎适配器**（`L1`）：JUnit4 / JUnit5 / TestNG 只负责"在何时调契约"，Cucumber 保持现有入口；
- **报告按三个视角重组**（`L3`）：每轮测试结果、比对内容、忽略字段清单——共用同一份 schema 3.0 数据，不改比对引擎；
- **比对分类收敛**：差异按 `DiffClass{IGNORED,VOLATILE,MISMATCH}` 三类走进报告清单；status code 不一致为**硬失败**，压过 INCONCLUSIVE；
- **通用配置 + 代码专项策略分工**：`api.migration.ignore.paths` / `volatile.*` 等配置承载跨 API 的通用环境噪音；`orderNumber`、`transactionNumber` 以及请求头随机值（如 UUID）等特定 API / 调用的动态值通过代码内 `ApiComparisonPolicy` 就近声明，策略随证据快照落盘，并在报告里标注来源。不新增 `api.migration.ignored.fields`。

设计原则：**契约稳定、身份唯一、引擎可插拔、降级显式、存量行为零回归**。

---

## 1. 现状评审（代码事实）

### 1.1 API 测试范式现状

| 维度 | 现状 | 代码锚点 |
|---|---|---|
| 框架自身 API 测试 | JUnit `@Test` 直接断言（TDD 风格） | `pw-api-core/src/test/` 约 20 个测试类 |
| 业务 API 案例 | codegen 生成的 BDD 场景，`src` 下无已提交 `.feature` | Glob 验证无 `**/src/**/*.feature` |
| 一行案例映射 | 一行 → 一条独立 Scenario，不合成 Outline | `ApiCaseScenarioGenerator.java:18`、`ApiCaseScenarioCodegenTest.java:40` |
| 期望落点 | feature 无 api 校验步骤；期望进生成 Steps 的 `API_EXPECTATIONS` | `ApiCaseScenarioGenerator.java:225` |

### 1.2 报告生成链

`CucumberWithPw`（`CucumberWithPw.java:88-90`）注册 `FrameworkCucumberEventListener` + `PwReportPlugin` → `ReportBus` → `RecordingSession.toOutcome` → `LocalReportSink`（`LocalReportSink.java:44`）：

`CaseFinished` 立即写 per-case JSON（真相源）→ `RunFinished` 并行渲染 `index.html` / `feature-*.html` / `email-report.html` / `monitor-failures.html` / `locator-health.html` / CSV / JUnit XML / assets。

### 1.3 迁移比对链

`ApiEvidenceEmitter.java:47` → `ReportingBridgeImpl.java:241` → `MigrationEvidenceSink` → `MigrationComparator.java:144` → `MigrationReportCli.java:49` → `MigrationHtmlRenderer` → `migration-report.ftl`。

- verdict 优先级：`EQUAL → PASS_WITH_WARN → FAIL → INCONCLUSIVE`（`MigrationComparator.java:37-38`）；
- `COMPARE` 恒 0，`ENFORCE` 对 `FAIL` / `INCONCLUSIVE` 返回 2（`MigrationReportCli.java:71-77`）；
- 配置集中在 `ConfigRegistry.java:993+`，不在 `ApiFrameworkConfig`；
- 无 HAR / 录制文件导入路径，输入只有两份快照目录。

### 1.4 现状缺陷清单（设计要解决的）

| # | 缺陷 | 证据 |
|---|---|---|
| D1 | `caseId` 双轨：证据侧读 `ScenarioContext`，报告侧按 `outcomeId`，靠精确 key 匹配 | `ApiEvidenceEmitter.java:102-109`、`MigrationEvidenceSink.java:396` |
| D2 | 纯 JUnit 无 case 绑定 → `caseId="-"` → 报告塌缩成 `uncased` | `ApiTestContext.java:101-110`、`MigrationHtmlRenderer.java:433` |
| D3 | `failedCases` 依赖 case test status，纯 API 恒 0 | `MigrationHtmlRenderer.java:117-123` |
| D4 | case 徽章取组内首个 API 的 verdict，多 API 时可能 falsely EQUAL | `migration-report.ftl:647,670` vs `MigrationHtmlRenderer.java:235` |
| D5 | 差异表藏在三层下钻深处，FAIL 差异默认折叠 | `migration-report.ftl:766`（`details` 无 `open`） |
| D6 | `source` 字段混了"引擎"和"范式"两个语义 | `PwReportPlugin.java:76,186`、`ReportBusLifecycleListener.java:150` |
| D7 | JUnit5 SPI 注册悬空：`LauncherSessionListener` 指向源码中不存在的类 | `pw-web-ui/.../LauncherSessionListener` 注册 `SuiteTeardownListener`，全仓 find 无此类 |
| D8 | status code 不一致会被 INCONCLUSIVE 覆盖、被 ignore 降级 | `MigrationComparator.java:327-334,353-355,387` |
| D9 | 只有全局配置入口：`Date` 等通用噪音可配，但 `orderNumber` / `transactionNumber` 以及请求头随机值（如 UUID）这类 API / 调用特有动态值无法在业务代码就近声明，也无法随证据快照落盘供离线比对消费 | `MigrationComparator.java:78-82,339`、`Entity.java:21-39`、`ApiCallEvidence.java:24-67`、`MigrationEvidenceSink.java:114-158`、`RandomStringUtil.java:221-226` |
| D10 | 14 个差异 type 散落裸字符串，报告无"忽略/mismatch"清单视图 | `MigrationComparator.java` 21 处 `addDiff`、`MigrationHtmlRenderer.java:936` |

---

## 2. 总体架构：三维正交 + 三层解耦

### 2.1 三个正交维度

| 维度 | 取值 | 归属 | 说明 |
|---|---|---|---|
| **引擎** | JUnit4 / JUnit5 / TestNG / Cucumber | L1 适配器 | 只负责"何时调生命周期" |
| **范式** | TDD / BDD | L2 契约（`CaseKind`） | 一个 case 是什么的语义，不是引擎属性 |
| **模式** | compare / single | L3 报告 | 视图形态，与范式无关 |

正交性例证：JUnit4 既能跑 BDD（`CucumberWithPw` 现有），也能跑 TDD（`@Rule`）。范式是 case 的属性，不是引擎的属性。

### 2.2 三层结构

```
┌──────────────────────────────────────────────────────────┐
│ L1 引擎适配器（薄，各 20-40 行，唯一耦合测试框架处）        │
│ JUnit4 Rule │ JUnit5 Extension │ TestNG ITestListener │ Cucumber Plugin
└───────────────────────┬──────────────────────────────────┘
                        │ CaseIdentity（引擎无关）
┌───────────────────────▼──────────────────────────────────┐
│ L2 生命周期核心（pw-core，零测试框架依赖）                  │
│  CaseKind{BDD,TDD} + CaseIdentity + caseId 单一权威来源     │
│  LifecycleDispatcher：幂等 / 并发 / 异常隔离 / 降级         │
└───────────────────────┬──────────────────────────────────┘
                        │ CaseStarted / CaseFinished / RunFinished
┌───────────────────────▼──────────────────────────────────┐
│ L3 消费层（彼此独立，按职责分模块）                         │
│ ReportBus→LocalReportSink │ MigrationEvidenceSink │ 自定义 sink
└──────────────────────────────────────────────────────────┘
```

**依赖倒置**：L2 不 import 任何 `org.junit` / `org.testng` / `io.cucumber`。适配器依赖核心，核心不依赖适配器。加第 4 个引擎 = 加一个 L1 类 + 一条 SPI 注册，L2/L3 零改动。

---

## 3. L2 统一生命周期契约

### 3.1 核心类型（新建于 `pw-core`）

```java
public enum CaseKind { BDD, TDD }

public record CaseIdentity(
    String caseId,     // L2 唯一生成，一次绑定三处
    CaseKind kind,     // BDD | TDD
    String engine,     // 追溯来源：JUNIT4 / JUNIT5 / TESTNG / CUCUMBER
    String feature,    // BDD: feature 名  /  TDD: 类名
    String scenario,   // BDD: scenario 名 /  TDD: 方法名
    List<String> steps,// BDD 有  /  TDD 空
    List<String> tags
) {}

public final class LifecycleDispatcher {
    public static StepHandle begin(CaseIdentity id);
    public static void finish(StepHandle h, TestResult result, Throwable error, long durationMs);
}
```

### 3.2 `begin` 的固定动作（顺序不可变、幂等）

1. `ScenarioContext.begin(caseId)` —— **TDD 也绑定**，消灭 `caseId="-"`（修 D1/D2）；
2. `ReportBus.startCase(caseId, feature, scenario, tags)`（`ReportBus.java:279-292`）—— 报告侧身份；
3. 把 `CaseKind` / `engine` 写入 outcome 与迁移快照的 `caseSource`（`MigrationEvidenceSink.java:391`）。

### 3.3 caseId 生成规则（按 kind，零回归）

| kind | 生成方式 | 代码锚点 |
|---|---|---|
| BDD | `OutcomeIdFactory.baseId(feature, line, scenario)` | `OutcomeIdFactory.java:30` |
| TDD | `timestampedId("类名#方法名[参数索引]")` | `OutcomeIdFactory.java:41` |

两者都经 L2 一处生成，杜绝双轨。`MigrationEvidenceSink.writeRun()` 的 `metas.get(entry.getKey())`（`:396`）由此能精确命中。

### 3.4 现有中间层的复用（不推倒重来）

- `FrameworkListener` 5 个 default 钩子（`FrameworkListener.java:29-63`）已是引擎无关契约的正确雏形；L2 继承它、补身份绑定。
- `FrameworkListenerBridge` 的异常隔离 + SPI 发现（`FrameworkListenerBridge.java:25-107`）保留。
- `ReportBusLifecycleListener` 的 `CUCUMBER→noop` 互斥（`:150`）与开关门控（`:153`）保留，但判定改读 `kind/engine` 而非 `source==GENERIC`（修 D6）。

---

## 4. L1 引擎适配器

### 4.1 适配矩阵

L1 适配器已落地：TDD 三引擎薄适配器收拢在可选模块 `pw-runner-adapter`（只依赖 pw-core + provided 框架 SPI，
业务按 runner 按需引入，见评审 #88）；Cucumber BDD 仍由 `pw-web-ui` 的 `CucumberWithPw` + `pw-reports` 的
`PwReportPlugin` 直接驱动 ReportBus（评审 #363 零回归口径）。

| 引擎 \ 范式 | BDD | TDD |
|---|---|---|
| JUnit4 | `CucumberWithPw`（`pw-web-ui/.../web/junit/CucumberWithPw.java`） | `TddLifecycleRule`（`pw-runner-adapter/.../runner/junit4/`，`@Rule`） |
| JUnit5 | cucumber-junit-platform-engine（未来） | `TddLifecycleExtension`（`pw-runner-adapter/.../runner/junit5/`，`InvocationInterceptor`） |
| TestNG | 需引 cucumber-testng | `TestNgLifecycleListener`（`pw-runner-adapter/.../runner/testng/`，`ITestListener`，按需引依赖） |

#### 场景兼容性矩阵（评审 #91）

引擎 × 场景的支持级别以代码内 `LifecycleCompatibilityMatrix`（`pw-core/.../core/lifecycle/`）为**唯一事实来源**，
由 `LifecycleCompatibilityMatrixTest`（全填满/无重复/级别断言）与各适配器测试钉住；文档表只做镜像，不再单独维护口径。

| 场景 | JUnit4 | JUnit5 | TestNG | Cucumber |
|---|---|---|---|---|
| 参数化（稳定逻辑键） | SUPPORTED | SUPPORTED | SUPPORTED | SUPPORTED（Outline 行号） |
| 并行 | LIMITED | LIMITED | LIMITED | LIMITED |
| 重试（retried 信号） | NOT_SUPPORTED | NOT_SUPPORTED | SUPPORTED | NOT_SUPPORTED |
| API 失败归类 | SUPPORTED | SUPPORTED | SUPPORTED | SUPPORTED |

口径说明：`LIMITED` 表示 L2 的 ThreadLocal 隔离已就绪，但并行需 runner 侧配置才生效；
`NOT_SUPPORTED` 表示引擎无对应 SPI，框架不模拟信号（尤其重试绝不误报）；
`API 失败`指被测接口异常被归为用例 FAILURE/ERROR 并发 failure 信号，不是让框架崩溃。
通用 `FrameworkListener` 桥路统一上报矩阵登记的 `GENERIC`（参数化/重试 `NOT_SUPPORTED`、并行 `LIMITED`、
API 失败 `SUPPORTED`）；未登记的历史别名（如 `JUNIT`）归一为 `GENERIC`，已登记的实际 runner 引擎原样保留。

### 4.2 TestNG 的依赖决策

TestNG 当前**全仓无依赖**（`pom.xml:36,73,219` 只有 JUnit4 + cucumber-junit；`pw-reports/pom.xml:31,145` 的 Jupiter 5.14.1 仅用于框架自身单测）。按开闭原则**只留 L1 锚点、业务确需时再引依赖**，不为不存在的场景付依赖成本。

### 4.3 悬空 SPI 修复（D7）

`pw-web-ui/src/main/resources/META-INF/services/org.junit.platform.launcher.LauncherSessionListener` 登记的 `SuiteTeardownListener` 在源码中不存在，会在 `ServiceLoader` 加载时失败。处理：补类或删注册，并加**SPI 契约测试**断言每条注册的类可加载。

---

## 5. 比对引擎硬化

### 5.1 比对分类枚举（收敛为 3 类，不穷举子类型）

```java
public enum DiffClass {
    IGNORED,   // 不参与比较 → "忽略字段"清单
    VOLATILE,  // 环境差异     → "易变字段"清单
    MISMATCH;  // 实质不一致   → "mismatch"清单
}
```

现有的 14 个技术子类型（`STATUS_MISMATCH`、`FIELD_MISSING`、`BODY_MISMATCH`…）**不再做枚举**，降级为 diff 的 `detail` 字符串（本就在 `type` 字段里，`MigrationHtmlRenderer.java:936` 已透出）。报告主视图按 `DiffClass` 分组，`detail` 在展开行时作技术备注。

`addDiff`（`MigrationComparator.java:668-676`）改收 `DiffClass` + `detail`；21 处调用（`:283,291,297,328,332,384,388,412,416,419,425,430,435,467,471,483,494,501,522,526,528`）归类。报告 JSON 的 `type` 仍写字符串，schema 不变，渲染层与旧报告零影响。

### 5.2 通用配置 + 代码专项策略（修 D9）

**分工原则**：配置文件承载跨 API、长期稳定的通用规则；代码设置承载某个 API / 某类响应独有的动态字段。二者不是替代关系，而是“基线 + 专项追加”。

| 来源 | 适用场景 | 现状 / 目标 | 语义 |
|---|---|---|---|
| 配置文件 | `Date` / `server` / `x-request-id` / `traceparent` 等环境噪音；所有 API 通用 | 已有 `api.migration.volatile.fields`、`api.migration.volatile.json.paths`、`api.migration.ignore.paths` | 全局基线，大小写不敏感；叶子名写法可覆盖任意层级 |
| 代码内策略 | `orderNumber` / `transactionNumber` / 某接口专属 `pageToken`；请求头值由测试运行时生成（如 UUID）；不同 API 返回结构不同 | 新增 `ApiComparisonPolicy`，挂在 `Entity` / `BaseStep`，随证据落盘 | 仅对该 API 调用生效，就近声明、可审计、不污染全局配置 |

> **不新增 `api.migration.ignored.fields`**：现有 `ignore.paths` 的叶子匹配（`MigrationIgnorePaths.java:100`）已经覆盖“字段名级、任意层级”；再开一个配置键会造成重复口径和配置漂移。

| 分类 | 差异 | 进报告 | 影响 verdict |
|---|---|---|---|
| COMPARABLE（默认） | 正常比对 | 是 | 可判 ERROR |
| VOLATILE | 降 WARN | 是（标 WARN） | `PASS_WITH_WARN` |
| IGNORED | 不参与比较 | 仅进忽略清单 | 否 |

**字段分类三层语义**（严格区分，避免混淆）：
- `volatile.fields` / `volatile.json.paths`：确实变了但业务可接受 → WARN，仍记录；`Date` 保持现有内置 volatile（`MigrationComparator.java:78`），不迁移到 ignored；
- `ignore.paths` / 代码 `ignoreFields(...)` / `ignorePaths(...)`：不参与比对 → IGNORED，不进 verdict；
- 规则来源必须进入 diff：报告区分 **内置 / 配置 / 代码**，否则“为什么这个字段没比”无法解释。

**代码专项策略示例**：

```java
baseStep.withMigrationComparison(ApiComparisonPolicy.empty()
        .ignoreFields("orderNumber", "transactionNumber")
        .ignorePaths("response.body.data.orderId")
        .volatileFields("serverDate")
        .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Request-Uuid")
        .ignoreRequestHeaders("X-Debug-Uuid"));
```

- `ignoreFields` 按叶子字段名匹配，header / body 任意层级生效；
- `ignorePaths` 采用当前内部路径语法（`response.body.items[*].amount`）；若未来接受 `$..field` 写法，必须在入口转成 canonical path，报告中只展示 canonical path；
- `volatileFields` 仍记差异、降 WARN；
- 策略是不可变值对象，`BaseStep` / `Entity` 持有实例，测试结束即随对象销毁，不存在全局可变状态；
- **status 例外**：任何来源的 `ignoreFields` / `ignorePaths` 都不得覆盖 `response.responseCode`，由 5.3 的硬失败规则统一兜底。

**请求头随机值（UUID 等）**：

- **生成侧不是缺口**：`pw-core/src/main/java/com/hsbc/cmb/hk/dbb/automation/utils/RandomStringUtil.java:221-226` 已有 `randomUUID()`（返回无连字符 32 位 hex），测试代码可直接把它作为 header 值；Entity 的 header Map 接受任意字符串值，无需改请求构造能力。
- **比对侧是缺口**：`MigrationComparator.java:339` 对 `request.headers` 走 `diffMap(..., header=true)`，随机值会按普通 `FIELD_MISMATCH` 判 FAIL；`ScrubGate` 的 `pw.report.scrub.extra-patterns`（`ScrubGate.java:30,353-359`）是**全局安全脱敏**，不能替代 API 级比较语义——它不区分 API、也不表达“header 必须存在但值形态可变”。
- **代码策略新增两类声明**：
  - `normalizeRequestHeaderValues(ValuePattern.UUID, "X-Request-Uuid", ...)`：两侧 header 都存在时才生效；只把**匹配 UUID 形态**的值归一为 `<uuid>` 再比较，不匹配的值仍按真实内容比较；header 缺失/多余仍是结构差异，不被归一吞掉。
  - `ignoreRequestHeaders("X-Debug-Uuid")`：连 header 本身都不参与比对时使用，按 `request.headers.*` 记 IGNORED。
- `ValuePattern` 只保留 `UUID` / `HEX_32` / `NUMERIC` 三个内置形态加 `custom(regex)`；其中 `UUID` 同时接受标准 `8-4-4-4-12` 与 `RandomStringUtil.randomUUID()` 的 32 位无连字符形式，避免工具类与比较器口径分裂。
- 归一只发生在比较器的 header 分支、且只对命中的值生效；不得复用 `ScrubGate.MASK` 作为归一标记，避免把“安全脱敏”和“业务可变的随机值”混成同一个信号。

### 5.3 status code 硬失败（修 D8）

现状：`responseCode` 比对走 `diffScalar`（`:353-355`），正常返回 FAIL，但被三条路径降级：
1. `bodyOverLimit` / `captureError` 先把 verdict 设为 INCONCLUSIVE（`:327-334`），`worse()` 按 ordinal 取大 → INCONCLUSIVE 压过 FAIL；
2. `ignorePaths` 命中 → IGNORE/EQUAL（`:383`）；
3. 一侧无响应码记 0（`apiSummary:824`），另一侧 200 → 也"不一致"，但属证据不全。

**规则**：

```java
boolean statusMismatch = baseCode >= 100 && baseCode <= 599
                      && candCode >= 100 && candCode <= 599
                      && baseCode != candCode;
diff.put("hardFail", statusMismatch);       // 仅 status 不一致为 true
return statusMismatch ? Verdict.FAIL : verdict;  // diffRecord 返回时硬覆盖
```

| 场景 | 判定 | 理由 |
|---|---|---|
| 两侧有效码不同（200 vs 500） | FAIL（硬，压过 INCONCLUSIVE / ignore） | 明确契约破坏 |
| 一侧无响应（0 vs 200） | INCONCLUSIVE（不硬失败） | 证据不全，非确定破坏 |
| status + body 都变 | FAIL | status 优先 |

优先级链：`STATUS_MISMATCH(两侧有效) → FAIL（硬）` ＞ `IGNORED → 不计` ＞ `VOLATILE → WARN` ＞ `其它 ERROR → FAIL` ＞ `证据不全 → INCONCLUSIVE（无硬失败时）`。

**默认决策**：硬失败压过用户 ignore 配置（status 是契约底线）；"有效码"定义为 100–599，0/负数视为无响应。

### 5.4 比对守卫（范式一致性）

`MigrationComparator.compare()`（`:144`）开头新增：baseline 与 candidate 的 `CaseKind` / identity scheme 不一致 → INCONCLUSIVE，进 `inconclusiveReasons`。用 BDD 基线对 TDD 候选本质不可比——判 FAIL 是假红，判 EQUAL 是假绿。现有 verdict 优先级天然支持。

---

## 6. 报告设计：三视角 + 三清单

### 6.1 信息架构

```
┌─ 结论横幅 ────────────────────────────────────┐
│ verdict + 原因(reasons[]) + 关键计数 + mode   │
└───────────────────────────────────────────────┘
┌─ ① 每轮测试结果 ──────────────────────────────┐
│ BASELINE 轮 │ CANDIDATE 轮                     │
│ Case/Method │ 状态 │ 耗时 │ 响应码 │ API 明细   │
│ （数据来自 report.runs.*，schema 3.0 现成）    │
└───────────────────────────────────────────────┘
┌─ ② 比对内容（扁平差异清单）───────────────────┐
│ 一行一差异：case / API / path / detail / 两侧值 │
│ 按 DiffClass 分组，FAIL/INCONCLUSIVE 默认展开   │
└───────────────────────────────────────────────┘
┌─ ③ 字段分类清单 ──────────────────────────────┐
│ 忽略(IGNORED) │ 易变(VOLATILE) │ 规则来源      │
└───────────────────────────────────────────────┘
```

### 6.2 数据基础（已存在，无需新增采集）

| 要求 | 现状 | 代码锚点 |
|---|---|---|
| 每轮测试结果 | 两轮完整 `run` + `cases[]` + `apis[]` 执行事实 | `MigrationComparator.java:232-234,765-810`；renderer `detailView/roundView:273-308` |
| 比对内容 | `api.diffs[]`（path/type/level/baseline/candidate）+ 分块 sections | `MigrationComparator.java:278-321`；`MigrationHtmlRenderer.java:444,931-943` |
| 忽略字段 | 现状：`effective.ignoredPaths`、`summary.ignoredFields`、IGNORE 级 diff；目标：追加 `effective.comparisonPolicy` 与 diff 的 `policySource`，区分全局配置 / 代码专项策略 | `MigrationComparator.java:214-215,243-251,383-385` |

### 6.3 视图按范式分支，比较逻辑共用

- BDD：`Feature → Scenario → API`（现有结构保留）；
- TDD：`Class → Method → API`（平铺，无 steps 列，修 D2 塌缩）；
- 共用：结论横幅、差异清单、状态统计。

上一轮讨论的"形态④（纯 API 单轮）"就是 **TDD + single** 组合，不新造报告类型。

### 6.4 具体修复

| 修复 | 位置 |
|---|---|
| 新增三个清单的 model 聚合（按 `DiffClass` 分组 diffs） | `MigrationHtmlRenderer.java`，新增方法 |
| `diffViews` 增 `diffClass` / `hardFail` / `policySource` / `policyScope` 字段 | `MigrationHtmlRenderer.java:931-943` |
| 快照记录 `comparisonPolicy`（含来源），comparator 按调用消费；两侧策略不一致写 `COMPARISON_POLICY_MISMATCH`，不静默取并集 | `ApiCallEvidence.java`、`MigrationEvidenceSink.java:114-158`、`MigrationComparator.java:304-318` |
| case 徽章取组内最严重 verdict，不用 `apis[0]` | `migration-report.ftl:647,670` |
| FAIL/INCONCLUSIVE 的 diff 默认展开 | `migration-report.ftl:766` 加 `open` |
| `failedCases` 改按响应码 / captureError 统计 | `MigrationHtmlRenderer.java:117-123`（数据已在 `MigrationEvidenceSink.java:437-442`） |
| 三个清单 + 结论横幅渲染 | `migration-report.ftl` 区块①②③ |
| `report-v2.css` 不改 | 迁移报告样式全在 `migration-report.ftl:38` 页面内 `<style>` |
| index / email 产物联通 | 见 6.5 —— `index.ftl` / `email-report.ftl` 加迁移入口与结论摘要 |

测试用**结构化 DOM 断言**（不靠字符串 `contains`）：`MigrationHtmlContractTest.java:69,118` 现有断言偏弱，需加强。

### 6.5 产物层联通：index / email / migration 三报告互通

**评审结论**：数据链独立合理，产物层割裂不合理。

| 维度 | 判定 | 理由 |
|---|---|---|
| email 内联样式、无 JS | 合理 | 邮件客户端约束（`EmailReportRenderer.java:25-36`），不该与 index 共用布局 |
| index/email 同源 outcome | 合理 | `LocalReportSink.java:116-212` 一次并行渲染；email model 复用 `SummaryHtmlRenderer.summaryModel`（`EmailReportRenderer.java:91-92`），口径一致 |
| 迁移报告数据链独立 | 合理且必须 | 输入是双快照目录、不访问 host（`MigrationComparator.java:27-28`），本质不是一次 run 的 outcome |
| 三者产物无互链 | **不合理** | `index.ftl` 无任何 migration 链接（已 Grep 验证）；用户从总览看不到迁移结论，两份报告各说各话 |
| email 不含迁移 verdict | 需决策 | CI 邮件通知门禁结果时，FAIL 可能看不到 |

**原则**：不合并渲染管线，只补交叉引用与统一入口。

1. **index 加迁移入口卡片**：`AggregateBuilder.indexModel`（`AggregateBuilder.java:89`）探测输出目录是否有 `migration-report.html`；有则注入 `migrationLink` + 从 `migration-report.json` 读出的 `migrationVerdict` / `migrationSummary`。`index.ftl` 在 Feature overview 卡后（`index.ftl:113` 之后）加条件卡片 `<#if migrationLink?has_content>`，**无产物时零渲染**，现有 tab/KPI/Feature 结构不动。
2. **migration 回链 index**：`migration-report.ftl:445-458` 的 topbar 加 `← Test Report` 链接指向 `index.html`。
3. **email 加迁移结论摘要**：`EmailReportRenderer.emailModel`（`:91-112`）只读 `migration-report.json` 的 `summary.verdict`，注入一行"API Migration: FAIL (X blocking)"；保持自包含、无 JS、内联样式约束（不改 `EmailReportRenderer.java:25-36` 的渲染策略）。
4. **产物路径约定**：`LocalReportSink` 与 `MigrationReportCli --out` 输出到同一 run 目录，互链用相对路径（`migration-report.html` / `index.html`）。不改 CLI 接口，只做文档约定 + 同目录探测。

> 约束变更：早期"index 不改"的限制已解除；本设计允许对 `index.ftl` 做**唯一一处**条件卡片改动（无产物时页面不变）。

---

## 7. 配置与代码策略分工

### 7.1 配置层：通用、跨 API 的基线

| 配置 | 语义 | 默认 | 变更 |
|---|---|---|---|
| `api.migration.enabled` | 采集总闸 | `false` | 不变 |
| `api.migration.mode` | COMPARE / ENFORCE | `COMPARE` | 不变 |
| `api.migration.volatile.fields` | 头部 / 正文叶子易变 → WARN | `date,server,x-request-id,...` | 不变；`Date` 保持内置 volatile |
| `api.migration.volatile.json.paths` | 正文易变 JSON path → WARN | `$..timestamp,...` | 不变 |
| `api.migration.ignore.paths` | 完整路径 / 叶子名 / 通配忽略 → IGNORED | 空 | 不变；字段名级忽略继续用它表达 |

所有键在 `ConfigRegistry.java:993+`，读取走 `ConfigReader`（对齐 v2 §5.2）。

> **不新增 `api.migration.ignored.fields`**：`MigrationIgnorePaths.java:100` 的叶子名匹配已经覆盖“字段名级、任意层级”；新增同义配置会造成口径分裂。若要把内置通用字段从 WARN 改为完全忽略，直接写 `api.migration.ignore.paths=date,x-request-id,...`，不改代码。

### 7.2 代码层：特定 API 的专项策略

**问题**：当前唯一注入入口是全局配置——`MigrationIgnorePaths.fromConfig()`（`MigrationIgnorePaths.java:46`）读系统属性，测试全靠 `System.setProperty`（`MigrationComparatorTest.java:223,256`），全局可变、并行串扰；`orderNumber` / `transactionNumber` 这类 API 特有动态字段无法在业务代码就近声明，也无法随证据快照进入离线比对。

**方案**：新增不可变值对象 `ApiComparisonPolicy`，由 `BaseStep` / `Entity` 持有，随证据链路落盘；配置作为通用基线，代码专项作为追加。原“只在 comparator 构造器传入 `ComparisonOptions`”的口径取消，因为它无法表达 API 级作用域，也无法进入快照审计。

```java
public final class ApiComparisonPolicy {
    public static ApiComparisonPolicy empty();
    public ApiComparisonPolicy ignoreFields(String... fields);   // 叶子字段名 → IGNORED
    public ApiComparisonPolicy ignorePaths(String... paths);     // canonical path → IGNORED
    public ApiComparisonPolicy volatileFields(String... fields); // 字段名 → WARN
    // 只归一匹配值，不忽略 header 本身：header 缺失/多余仍是结构差异
    public ApiComparisonPolicy normalizeRequestHeaderValues(
            ValuePattern pattern, String... headers);
    // header 整体不参与比对
    public ApiComparisonPolicy ignoreRequestHeaders(String... headers);
}

public enum ValuePattern {
    UUID, HEX_32, NUMERIC;                 // 内置少量形态
    public static ValuePattern custom(String regex) { ... }
}

// pw-api-core：靠近请求与断言声明
baseStep.withMigrationComparison(ApiComparisonPolicy.empty()
        .ignoreFields("orderNumber", "transactionNumber")
        .ignorePaths("response.body.data.orderId")
        .volatileFields("serverDate")
        .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Request-Uuid")
        .ignoreRequestHeaders("X-Debug-Uuid"));
```

传播链路：

`Entity.comparisonPolicy` → `ApiEvidenceEmitter.emit` → `ApiCallEvidence.comparisonPolicy` → `MigrationEvidenceSink.toRecord` 写 `comparisonPolicy` 节点 → `MigrationComparator.diffRecord` 按调用消费。其中 `normalizeRequestHeaderValues` 在 `diffMap` 的 header 分支、值比较前生效；`ignoreRequestHeaders` 复用 `request.headers.<name>` 路径的 IGNORE 规则。

治理规则：

- **作用域**：per `BaseStep` / `Entity`，不进 `System` 全局状态；对象不可变，方法返回新实例；
- **叠加顺序**：内置 volatile（不可删）→ 全局配置 → 代码专项追加；不提供删除内置项入口；
- **status 不可覆盖**：任何来源的策略都不得把 `response.responseCode` 标为 IGNORED，由 5.3 硬失败兜底；
- **随机值边界**：归一只命中匹配的值形态；header 缺失/多余、非 UUID/非声明形态的值仍按真实内容比对；不得复用 `ScrubGate.MASK` 作为归一标记；
- **策略漂移**：以 candidate 快照的策略为当前契约权威；若 baseline/candidate 策略不同，写 `COMPARISON_POLICY_MISMATCH`，不静默取并集；旧快照缺 `comparisonPolicy` 节点时记 `POLICY_SNAPSHOT_MISSING` WARN，仍按 candidate 策略执行；
- **可解释**：报告“字段分类清单”的“规则来源”区分内置 / 配置 / 代码，并展示 canonical path。

测试改造：`MigrationComparatorTest.java:223,256` 等配置用例保留，用于守护通用配置；新增 `ApiComparisonPolicyTest` 验证不可变性 / 路径归一化 / status 保护；`MigrationEvidenceSinkTest` 验证策略进入快照；`MigrationHtmlContractTest` 验证来源展示。

---

## 8. 质量属性与护栏

- **并发**：`caseId` 绑定走 `ThreadLocal`（`ScenarioContext.java:37-54`）；dispatcher 幂等 + 异常隔离（`FrameworkListenerBridge.java:35-107`）。
- **可追溯**：每产物反查 `runId → caseId → engine`；`caseSource`（`MigrationEvidenceSink.java:391`）不丢；每条忽略/易变 diff 带 `policySource`（内置 / 配置 / 代码）。
- **策略作用域**：代码专项策略只在 `BaseStep` / `Entity` 实例内生效，不可变、不外溢到全局；全局配置仍是跨 API 基线。
- **策略漂移护栏**：快照记录 `comparisonPolicy`；两侧不一致显式报 `COMPARISON_POLICY_MISMATCH`，旧快照缺节点报 `POLICY_SNAPSHOT_MISSING`，不静默合并。
- **不变量**：status code 两侧均为 100–599 且不同 → 硬 FAIL，任何来源的 ignore / volatile 规则都不得覆盖。
- **可验证**：L2 契约测试 + 三引擎"同一测试产出 event 等价"对拍测试（防适配器语义漂移）。
- **治理**：`api.migration.*` 总闸保留；报告生成永远离线（不访问 host）；fail-closed 语义——证据不完整降 INCONCLUSIVE（`MigrationComparator.java:37-38`）。
- **向后兼容**：BDD 路径迁入 L2 但 `PwReportPlugin` 入口不变（`CucumberWithPw.java:88-90`），`ApiCaseScenarioGenerator` 的"一行一 Scenario"决策不动（已有记忆与测试保护）。

---

## 9. 落地计划（按风险从低到高）

| 阶段 | 内容 | 关键文件 | 验证 |
|---|---|---|---|
| 0 | SPI 契约测试 + 清悬空 `SuiteTeardownListener`；确认工作树预存改动不碰 | `META-INF/services/...`、`git status` | 契约测试 |
| 1 | L2 契约（`CaseKind`/`CaseIdentity`/`LifecycleDispatcher`）+ caseId 单一来源 + `source` 拆 engine/kind | `pw-core`、`ReportBus.java:279` | `ApiTestContextLifecycleTest`、`ReportBusLifecycleListenerTest`、`MigrationEvidenceSinkTest` |
| 2 | BDD 迁入（`PwReportPlugin` 声明 `kind=BDD`，零回归） | `PwReportPlugin.java:76`、`CucumberWithPw.java:88` | `ApiCaseScenarioCodegenTest` + Cucumber 契约测试 |
| 3 | 比对引擎硬化：通用配置保留 + 代码内 `ApiComparisonPolicy` 随证据落盘 + 随机请求头值形态归一（UUID 等）+ DiffClass 3 类 + status 硬失败 + 策略漂移护栏 + 范式守卫 | `ConfigRegistry.java:993+`、`Entity.java:21-39`、`ApiEvidenceEmitter.java:64`、`ApiCallEvidence.java:24-67`、`MigrationEvidenceSink.java:114-158`、`MigrationComparator.java:339`、新增 `ApiComparisonPolicy.java` / `ValuePattern.java` | `MigrationComparatorTest`（status 硬失败 / ignore 冲突 / 漂移 / 随机 header 缺失与非形态值）、`ApiComparisonPolicyTest`（不可变 / 路径归一化 / UUID 两形态 / status 保护）、`MigrationEvidenceSinkTest`（策略入快照）、`MigrationHtmlContractTest`（来源展示） |
| 4 | 报告三区块改版 + 徽章/展开/failedCases 修复 | `MigrationHtmlRenderer.java`、`migration-report.ftl` | `MigrationHtmlContractTest`（结构化 DOM 断言） |
| 4b | 产物层联通：index 入口卡片 + migration 回链 + email 结论摘要（6.5） | `AggregateBuilder.java`、`index.ftl`、`migration-report.ftl`、`EmailReportRenderer.java`、`email-report.ftl` | `MigrationHtmlContractTest` + index/email 契约测试（结构化 DOM） |
| 5 | TDD JUnit4 适配器（`@Rule`）+ TDD 视图 | 新增 `@Rule` 类 | 对拍契约测试 |
| 6 | JUnit5 / TestNG 适配器（按需引依赖，只加 L1 类） | 新增适配器类 + SPI | 三引擎对拍测试 |

**可独立先做**：阶段 3（比对硬化）不依赖 L2 契约，可单独落地，立即解决通用配置 / 代码专项策略分工、随机请求头值、Date / correlation-id / status 判定问题。

---

## 10. 测试方案

| 测试类 | 覆盖 |
|---|---|
| `ApiTestContextLifecycleTest` | TDD/BDD 下 `ScenarioContext` 绑定与清理 |
| `ReportBusLifecycleListenerTest` | source/kind 互斥、幂等、开关门控 |
| `MigrationEvidenceSinkTest` | caseId 精确配对、`caseSource` 标注、`comparisonPolicy` 入快照 |
| `MigrationComparatorTest` | 通用 `ignore.paths`、代码策略解析、随机 header 值归一（两侧 UUID 相等、非 UUID 仍比对、header 缺失/多余仍 FAIL）、status 硬失败（含 ignore 冲突与 0 vs 200）、策略漂移、范式守卫、DiffClass 归类 |
| `ApiComparisonPolicyTest` | 不可变性、叶子名 / canonical path 归一化、`ValuePattern.UUID` 覆盖标准与 32 位无连字符两种形态、status 不可忽略 |
| `MigrationHtmlContractTest` | 三清单结构、`policySource` 来源展示、case 徽章最严重 verdict、默认展开、三视角 DOM 断言 |
| 新增 SPI 契约测试 | 每条 `META-INF/services` 注册类可加载 |

---

## 11. 风险与缓解

| 风险 | 缓解 |
|---|---|
| BDD 存量回归 | 阶段 2 保持 `PwReportPlugin` 入口与 caseId 生成规则不变；契约测试守护 |
| BDD 侧 caseId 双轨静态不可确认 | 阶段 1 用契约测试实测业务 hook 是否 bind，再统一 |
| TestNG 引依赖的架构成本 | 只留 L1 锚点，业务确需再引；阶段 6 按需 |
| 报告 schema 变动影响旧报告 | 报告 JSON `type` 仍写字符串，schema 3.0 不变；新字段向后兼容 |
| 硬失败改变既有 verdict 口径 | 限定"两侧有效码不同"才硬失败；更新 `MigrationComparatorTest` 相关断言 |
| 策略漂移 / 旧快照无策略节点 | candidate 快照策略为当前契约权威；`COMPARISON_POLICY_MISMATCH` / `POLICY_SNAPSHOT_MISSING` 显式入报告；不静默取并集 |
| 随机值归一误隐藏真实回归 | 只对声明 header 且匹配 `ValuePattern` 的值归一；header 缺失/多余、非匹配值仍按结构/内容判 FAIL；`ScrubGate.MASK` 不参与业务归一 |

---

## 12. 附录：关键代码锚点索引

| 主题 | 文件:行 |
|---|---|
| 一行一 Scenario 契约 | `pw-codegen/.../ApiCaseScenarioGenerator.java:18`、`.../ApiCaseScenarioCodegenTest.java:40` |
| 期望清单落点 | `ApiCaseScenarioGenerator.java:225` |
| Cucumber Runner 插件注册 | `pw-web-ui/.../CucumberWithPw.java:88-90` |
| 报告落盘时序 | `pw-reports/.../LocalReportSink.java:44` |
| 迁移 CLI 与退出码 | `pw-reports/.../MigrationReportCli.java:49,71-77` |
| verdict 枚举 | `MigrationComparator.java:37-38` |
| 报告 runs 明细 | `MigrationComparator.java:232-234,765-810` |
| caseId 精确配对 | `MigrationEvidenceSink.java:396` |
| caseSource 标注 | `MigrationEvidenceSink.java:391` |
| 证据 caseId 来源 | `pw-api-core/.../ApiEvidenceEmitter.java:102-109` |
| 框架的 5 钩子 SPI | `pw-web-ui/.../FrameworkListener.java:29-63` |
| 桥接异常隔离 | `FrameworkListenerBridge.java:25-107` |
| GENERIC 门控与互斥 | `ReportBusLifecycleListener.java:145-154` |
| `startCase`/`finishCase` | `ReportBus.java:279-292,398-416` |
| 身份生成 | `OutcomeIdFactory.java:30,41` |
| 配置定义区 | `ConfigRegistry.java:993+`（volatile `:1059`、volatile json `:1066`、ignore paths `:1079`） |
| 忽略路径匹配规则 | `MigrationIgnorePaths.java:17-24,76-108` |
| 代码策略挂载点 | `BaseStep.java:37`、`Entity.java:21-39` |
| 证据 DTO | `ApiCallEvidence.java:24-67,239-273` |
| 证据组装 | `pw-api-core/.../ApiEvidenceEmitter.java:47-94` |
| 快照写入 | `MigrationEvidenceSink.java:114-158` |
| 单 API 成对比较 | `MigrationComparator.java:304-318` |
| 请求头比较分支 | `MigrationComparator.java:339` |
| 随机 UUID 生成工具 | `pw-core/src/main/java/com/hsbc/cmb/hk/dbb/automation/utils/RandomStringUtil.java:221-226` |
| 安全脱敏规则（非比较语义） | `ScrubGate.java:30,353-359` |
| diff 视图构造 | `MigrationHtmlRenderer.java:931-943` |
| 报告模板页面样式 | `migration-report.ftl:38` |
| 单轮视图段 | `migration-report.ftl:497-519,792-874` |
