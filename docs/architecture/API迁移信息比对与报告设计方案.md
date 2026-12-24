# API 迁移信息比对与报告设计方案（v2）

> **当前实现口径（2026-12-24 R7 收敛）**：公开配置只保留 `api.compare.target.base-uri`
> （环境变量 `API_COMPARE_TARGET_BASE_URI`）和 `api.compare.redact`（环境变量
> `API_COMPARE_REDACT`）；配置目标地址后由 Maven Reactor 层 Core Extension
> `pw-maven-extension` 自动完成一次 clean、Baseline/Target 两轮串行子构建（各自独立报告根，
> 支持多模块快照汇总与同址历史 Baseline 复用）、最终 attempt 归一化比对、Target 主报告发布、
> `api-compare/latest.json` 指针与 index/email 刷新；外层同时回传子构建失败退出码，
> 并在两轮测试均成功但比对结论为 `FAIL` / `INCONCLUSIVE` 时以固定门禁退出码 `3` fail-closed
> （无 mode/ENFORCE 开关，公开配置仍只有上述两项）。
> 测试 JVM 的 `MigrationEvidenceSink` 只负责单轮采集与快照合并，不再启动 Maven 子进程；
> 快照目录为 `migration/<moduleKey>/<runId>/<role>`。已删除 `api.migration.*`、CLI 对比命令、
> Maven 插件参数、`pw.internal.compare.*` 调优配置以及无生产调用方的 `CompareOrchestrator`
> （`ComparePlan` 仅保留被扩展复用的快照校验与历史发现）；下文历史设计中的开关、CLI、参数表只保留
> 设计推演参考，以当前源码与 `pw-maven-extension`、`ComparePlan.java`、`MigrationComparator.java` 为准。

> 状态：设计定稿（v1 评审后按源码事实重写）
> 适用模块：`pw-core`（证据 DTO / 桥接接口 / 配置登记）、`pw-api-core`（调用点投递证据）、`pw-reports`（脱敏 / 落盘 / 比对 / 渲染）
> 关键词：API 迁移、双 Host 比对、`FULL_HOST_URL`、正文旁路落盘、脱敏、CI 准入门禁
> 边界：**本方案不涉及 MCP**——不注册 MCP 工具、不新增 MCP skill、不依赖 `pw-mcp-runtime`。全部能力是模块内的 Java 组件加离线入口。

---

## 0. 结论摘要

1. **只做一件事**：同一套 API 用例分别打在"迁移前 Host"和"迁移后 Host"上，两轮各产一份**脱敏后**的证据快照，离线逐字段比对，产出展示全部请求/响应信息的 JSON + HTML。
2. **覆盖入口不新增参数**：候选 Host 只由 `FULL_HOST_URL` 注入（`ConfigReader.getProperty(Constants.FULL_HOST_URL)`），不引入第二套 Host 参数。
3. **开关默认关闭**：`api.migration.enabled=false`。关闭时零采集、零落盘、零新增调用开销。
4. **进程隔离、两阶段**：基线轮不设 `FULL_HOST_URL`，候选轮由流水线设置。两轮各出快照，再由比对器离线配对。不在同一 JVM 里切 Host。
5. **正文不截断**（v2 核心变更）：证据正文走**旁路落盘**（sidecar 文件），记录里只留 `sha256` / `bytes` / `preview`。比对时按流式读取 sidecar。不设 512 字符预览截断。
6. **采集与脱敏分层**（v2 核心变更）：`pw-api-core` 只负责"投递原始证据"，不落盘、不脱敏、不认识 `ScrubGate`；`pw-reports` 实现落盘与脱敏。方向与既有 `ReportingBridge` 一致，不产生反向依赖。
7. **开关必须走 `ConfigReader`**（v2 核心变更）：`ApiFrameworkConfig` 读的是 `ConfigFactory.parseFile` 快照，**不认系统属性**，用它读迁移开关会导致 `-Dapi.migration.enabled=true` 静默失效。
8. **比对器只有一份**：落在 `pw-reports`（已有 Jackson + FreeMarker），输入两份快照 JSON，输出 `migration-report.json` + `migration-report.html`，不依赖 `pw-api-core` 任何类型。
9. **CI 两种模式**：`COMPARE`（默认，只出报告）与 `ENFORCE`（存在 ERROR 级差异时非零退出）。

---

## 1. 背景、目标与非目标

### 1.1 背景

API 迁移（换域名 / 换网关 / 换后端实现）最需要的不是"用例跑通了没有"，而是"**同一个 API 在迁移前后，请求和响应到底差了什么**"。现有报告能看单次调用明细，但缺少：

- 同一 API 在两个 Host 上的**成对视图**；
- **全字段**（请求头、Query、Form、Cookie、Path 参数、Body、状态码、响应头、响应 Cookie、响应体）的结构化比较；
- 排序后再比较的确定性（否则 Map 迭代顺序就会造成假差异）；
- 可由流水线控制的开关与覆盖入口。

### 1.2 目标与验收口径

| 编号 | 目标 | 验收口径 |
|---|---|---|
| G1 | 同一 API 在两 Host 上成对比较 | 稳定键（含用例维度，§7）相同的记录进入同一比较单元 |
| G2 | 比较全部请求信息与全部响应信息 | 报告覆盖证据 DTO 的全部字段类别，无遗漏；有单测逐字段断言 |
| G3 | 报告展示所有 API 信息 | JSON 每个 API 一条完整记录；HTML 可展开每个字段组 |
| G4 | 排序后比较 | 同内容不同顺序的 Map / Header / JSON Object 判等，有单测证明 |
| G5 | 配置开关 | 默认关闭、零行为变化；`-D` 与 `ENV` 两种注入都能生效（§5.3 有实测口径） |
| G6 | 企业可用 | 脱敏、保留期、审计、CI 退出码、分阶段准入全部明确 |
| G7 | 大正文不失真 | 超长正文不截断、不丢差异、不 OOM（§8.2） |

### 1.3 非目标

- 不新增 Host 覆盖参数，`FULL_HOST_URL` 是唯一入口。
- 不在报告中体现覆盖来源 / 环境变量名 / 配置文件路径。
- 不做流量录制回放，不重放写请求（见 `docs/architecture/后台API重放准入规则.md`）。本方案是**执行两轮正常用例**，不是抓取后二次发起。
- 不替换现有 Serenity 兼容报告；迁移报告是并存的独立产物。
- 不比较 `elapsedMs` 等性能指标（只采集、展示，不判差异等级）。
- **不引入 MCP 能力**：不新增 `pw-mcp-runtime` 工具、不新增 skill、不改 `mcp.json`。迁移比对是构建期/流水线期的离线计算。

---

## 2. 现有代码锚点（评审后按源码核对）

| 锚点 | 位置 | 事实 |
|---|---|---|
| Host 覆盖入口 | `pw-api-core/.../api/domain/enums/APIResources.java:9-15` | `BASE_URI.toString()` 先 `ConfigReader.getProperty(Constants.FULL_HOST_URL)`，`null` 或空串时回退 `ConfigProvider.getConfig("api.base.uri").getString("default")`。 |
| 常量 | `pw-api-core/.../api/utility/Constants.java:9` | `String FULL_HOST_URL = "FULL_HOST_URL";` |
| 配置层序 | `pw-core/.../common/config/ConfigReader.java:167-170, 241-260, 285-287` | 已登记键取声明层序，未登记键取 `DEFAULT_PRECEDENCE`（系统属性 → 环境变量 → 配置文件 → 默认值）；`.`/`-` 转 `_` 大写映射环境变量。 |
| `Entity` 字段 | `pw-api-core/.../api/core/entity/Entity.java:20-96` | 有 `baseUri/basePath/endpoint/requestHeaders/pathParams/queryParams/formParams/cookies/requestPayload/responsePayload/responseCode/responseHeaders/responseCookies`；**没有** `method` / `url` / `kind` / `requestBody`。 |
| `Entity` 两条构造路径 | 同上 `:40-45`（无参）、`:72-96`（带 env 拷贝） | 无参构造取 `ApiFrameworkConfig.getDefaultBaseUri()`（键 `api.base.uri.default`）；拷贝构造在 `:88` 取 `APIResources.BASE_URI`（键 `api.base.uri` → `default`）。两键**同叶**，正常配置下等价。 |
| 真实构建路径 | `pw-api-core/.../api/core/entity/EntityBuilder.java:40-56, 106-113` | `buildInternal` 先 `new Entity()` 再 `new Entity(entity, env)`，最终 `baseUri` 恒来自 `APIResources`；**只有 `buildNull()` 保留无参构造产物**。 |
| 结构化记录 | `pw-core/.../common/reporting/ApiOperationRecord.java:23-47` | 字段 `kind/entityName/method/baseUri/basePath/endpoint/url/status/error/proxyHost/proxySchema/proxyPort/responseCode/elapsedMs/requestBody/responseBody/pathParams/queryParams/formParams/cookies/requestHeaders/responseHeaders/responseCookies`。 |
| 现有采集点 | `pw-api-core/.../api/client/rest/AbstractRestJob.java:232-266, 340-350` | 落给 `ApiOperationRecord` 的正文经 `previewBody()` → `describeBody()`，`BODY_PREVIEW_MAX_CHARS = 512`（`:40`），超长 `substring(0,512) + "*****"`；失败时 `responseBody = null`。**该路径不可用于全量比对**。 |
| 响应采集不受日志开关控制 | `AbstractRestJob.java:501-512` | `applyResponse` 无条件写回状态码 / Cookie / body / headers；只有 `logRequestOnce`（`:494`）受 `api.request.response.logging.enabled` 控制。 |
| 脱敏闸门 | `pw-reports/.../report/event/ScrubGate.java:141-215` | `scrub(ApiOperationRecord)` 返回新实例；掩码 `*****`；敏感头/Cookie 按名掩码；Bearer/JWT/`sk-`/长 base64 按模式掩码。 |
| 闸门实际入口 | `pw-reports/.../report/event/ReportBus.java:557, 651` | 只有这两处 `scrub.scrub(record)`，都在 `pw-reports` 内部。 |
| 报告桥 | `pw-core/.../common/reporting/ReportingBridge.java:275, 318, 328` | 接口在 `pw-core`，实现（`ReportingBridgeImpl`）在 `pw-reports`。这是本方案新增通道的正确缝。 |
| 报告目录 | `pw-reports/.../report/config/PwReportsConfig.java:72-98` | 只由 `pw.report.output`（环境变量 `PW_REPORT_OUTPUT`）决定，缺省 `target/reports`；旧键 `framework.output.directory` 兼容回落**已移除**。 |
| 依赖方向 | 各模块 `pom.xml` | `pw-api-core → pw-core`；`pw-reports → pw-core`；`pw-web-ui → pw-reports`。**`pw-reports` 不依赖 `pw-api-core`**，`pw-api-core` 也不依赖 `pw-reports`。业务仓测试 classpath 同时含两者。 |

> **已删除的死键（v2 一并清理）**：`framework.output-directory` 登记项、`ApiFrameworkConfig.FRAMEWORK_OUTPUT_DIRECTORY`、`ApiFrameworkConfig.getReportOutputDirectory()` 全仓零调用，本次改动已移除；同时移除同类死面：`logging.console.pattern` / `logging.file.enabled` / `logging.file.pattern` 三个无人读取的键与配套 4 个访问器、`getSocketTimeoutDefault()`、`getErrorMessage()` / `getEndpointNullErrorMessage()`。第二批又移除了两个"声明了但从未生效"的键——`http.connection.pool.max-total` / `max-per-route`（`httpClientFactory` 注入会被 rest-assured 强转成 `AbstractHttpClient`，实测整批用例失败，池大小在本版本组合下不可调）与 `picker.wait.timeout.ms`（拾取器实现已不存在）。**迁移产物目录因此不做任何继承，只认 `pw.report.output`。**

### 2.1 约束 C-1（修正后的口径）

v1 把"部分 API 命中旧 Host"写成普遍风险，与 `EntityBuilder` 实际调用链不符。精确口径：

- `EntityBuilder.build(name)` → `buildInternal` → 最终 `Entity(entity, env)`，`baseUri` 取 `APIResources.BASE_URI`，`FULL_HOST_URL` **生效**。
- `EntityBuilder.buildNull()` → `new Entity()` + `setBaseUri(...)`，动态赋值覆盖，实际不受影响。
- 真正需要收敛的是 `Entity()` 无参构造绕过单一入口这件事本身：任何裸 `new Entity()` 的代码（含第三方扩展、测试夹具）都会绕开 `FULL_HOST_URL`。

**修法（v2）**：新增 `api/host/ApiHostResolver`，唯一实现委托 `APIResources.BASE_URI`；`Entity()` 无参构造改为调用它。这是一处**行为对齐**，不是新机制；并且必须补一条单测断言"两键同叶配置下，两条构造路径返回同一值"。若有人把 `api.base.uri` 写成字符串（非对象），`ConfigProvider.getConfig("api.base.uri").getString("default")` 会抛——该失败口径在 `ApiHostResolver` 中显式捕获并给出可读报错，不再向上冒 Typesafe 异常。

---

## 3. 术语

| 术语 | 定义 |
|---|---|
| **基线轮（baseline）** | 不设置 `FULL_HOST_URL` 的测试执行，使用配置默认 Host（迁移前）。 |
| **候选轮（candidate）** | 由流水线设置 `FULL_HOST_URL` 的测试执行，打到迁移后 Host。 |
| **证据（evidence）** | 一次 API 调用的原始请求/响应快照，未脱敏，仅在内存与进程内传递。 |
| **快照（snapshot）** | 脱敏后的证据集合，落盘为 JSON（正文落 sidecar）。 |
| **稳定键（stable key）** | 跨轮配对同一 API 的键，见 §7。 |
| **sidecar** | 正文旁路文件，`<runId>/bodies/<hash>.req` / `.resp`，避免大正文进内存与 JSON。 |
| **规范化（canonicalization）** | 排序、统一空值表示、易变字段归一化后的可比较形态。 |
| **verdict** | 单 API 或整体的结论枚举：`EQUAL` / `PASS_WITH_WARN` / `FAIL` / `INCONCLUSIVE`。 |

---

## 4. 总体架构与执行模型

### 4.1 两阶段流程

```
┌──────────────────────────── CI Job ────────────────────────────┐
│                                                                │
│  ① baseline 执行                 ② candidate 执行               │
│  FULL_HOST_URL 未设置            FULL_HOST_URL=https://new      │
│         │                                │                     │
│         ▼                                ▼                     │
│  AbstractRestJob.reportApiOperation（既有发出点）                │
│         │  api.migration.enabled=true 时旁路投递                │
│         ▼                                ▼                     │
│  ApiEvidenceEmitter.build(...)   ← pw-api-core，不认识 ScrubGate │
│         │  ReportingBridge.recordApiEvidence(evidence)          │
│         ▼                                ▼                     │
│  MigrationEvidenceSink           ← pw-reports 实现              │
│         │  1) ScrubGate.scrub(evidence)                         │
│         │  2) 正文写 sidecar，记录留 sha256/bytes/preview        │
│         │  3) 缓冲后 flush 到分片 JSON                          │
│         ▼                                ▼                     │
│  baseline-snapshot/              candidate-snapshot/            │
│         │                                │                     │
│         └──────────────┬─────────────────┘                     │
│                        ▼                                        │
│  ③ MigrationComparator（离线，纯 JSON，pw-reports）              │
│         stableKey 配对 → 规范化 → 逐字段 diff → verdict          │
│                        │                                        │
│         ┌──────────────┴──────────────┐                         │
│         ▼                             ▼                          │
│  migration-report.json        migration-report.html             │
│         │                                                        │
│         ▼                                                        │
│  ④ 门禁：COMPARE=只出报告；ENFORCE=有 ERROR 则非零退出            │
└────────────────────────────────────────────────────────────────┘
```

### 4.2 为什么必须进程隔离

- `APIResources.BASE_URI` 每次调用实时读 `FULL_HOST_URL`，但 `ConfigProvider` 对 Typesafe Config 有 per-thread 快照（`ConfigProvider.java:436-458`），`Entity` 拷贝构造会二次加载配置。同进程切 Host 极易出现轮次串味。
- 进程隔离让"覆盖是否生效"由**产物里的实际 `baseUri`** 自证，而不是靠日志推断。
- 基线快照可作 CI 缓存复用；候选轮失败不影响基线证据。

### 4.3 产物路径与 runId

产物根目录 = `pw.report.output`（环境变量 `PW_REPORT_OUTPUT`），**不再继承任何 api 侧键**。

| 产物 | 相对路径 | 消费者 |
|---|---|---|
| 基线快照 | `<output>/migration/<runId>/baseline/snapshot.json` + `bodies/` | 比对器、审计归档 |
| 候选快照 | `<output>/migration/<runId>/candidate/snapshot.json` + `bodies/` | 比对器、审计归档 |
| 比对报告 | `<output>/migration/<runId>/migration-report.json` | CI 门禁、归档 |
| 比对视图 | `<output>/migration/<runId>/migration-report.html` + `assets/` | 人工复核、流水线附件 |

**两轮 = 两个进程、两个 `runId`**（v2 修订，原"两轮共享一个 runId"作废）：

| 轮次 | 进程 | `api.migration.role` | `runId` |
|---|---|---|---|
| 基线 | JVM #1（不设 `FULL_HOST_URL`） | `BASELINE`，或 `AUTO` 推断为 baseline | 进程启动时生成 `<yyyyMMdd-HHmmss>-<pid>` |
| 候选 | JVM #2（设 `FULL_HOST_URL`=新 Host） | `CANDIDATE`，或 `AUTO` 推断为 candidate | 同上，pid 不同 → 必然不同 |

- `runId` 解析顺序：`api.migration.runId`（系统属性/环境变量/配置文件）→ 缺省 `<yyyyMMdd-HHmmss>-<pid>`（`FrameworkClock` 取时 + 进程号，同秒并发两个 JVM 也不会撞目录）。
- **`runId` 是"这一轮是谁跑的"的标识，不是配对键**。配对由 CLI 显式给出的两个角色目录决定：`MigrationReportCli --baseline <dir> --candidate <dir> --out <dir>`；报告在 `evidence.runs.{baseline,candidate}` 各记一份 `{runId, role, records, snapshotComplete}`，顶层不再有 `runId`。
- 基线快照可作 CI 缓存复用（`--baseline` 指回历史目录），但**不改变"先基线、后候选"的串行顺序**。

#### 4.3.1 两轮执行纪律：同一账号、严格串行

两轮用**同一个账号、同一套用例**，一轮跑完再跑下一轮：

| 纪律 | 原因 |
|---|---|
| 同一账号 | 换账号会换 `profile` / `role` / 菜单可见项（靶场 `/api/profile/list`、`/api/leftmenu/*` 按账号返回），这些差异是**环境噪音**，会把真正的契约差异埋掉 |
| 严格串行：第 1 轮**进程退出**后才起第 2 轮 | `single` SSO 语义下同账号再次登录会踢掉旧会话（真实 DBB 同样如此："cannot log in the same profile simultaneously"）。两轮重叠时第 1 轮中途变 401，报告里会出现成片 `STATUS_MISMATCH`，而那是自己造成的 |
| 不并行、不用 matrix 同时打两个 Host | 同上；并行只在"不同账号 + `env`/`multi` 模式"下成立，不在本期口径内 |

判定"这一轮真的完成了"看三条，缺一条就不要起下一轮：

1. 进程已退出（`ShutdownCoordinator` 已执行，`snapshot.json` 已合并、`part-*` 已删除）；
2. `<output>/migration/<runId>/<role>/snapshot.json` 存在；
3. `meta.json` 的 `records` 与预期用例规模一致（至少不为 0，且 `snapshotComplete=true`）。

另外两项会话参数要覆盖单轮时长，否则长套件会在**轮内**掉会话：`/api/sessions/ttl`、`/api/sessions/idle`（靶场默认不超时，真实环境按需放宽）。

### 4.4 落盘时机与并发（v2 新增）

- **缓冲 + 分片**：sink 在内存积累到 `api.migration.flush.records`（默认 200）条或单条 sidecar 写完立即 flush 一次分片文件；不逐条重写主 JSON。
- **分片命名**：`snapshot.part-<pid>-<threadHash>-<seq>.json`，天然避免并行写冲突。
- **合并时机**：`snapshot.json` 在 JVM 结束时由 `ShutdownCoordinator` 钩子合并所有 part 并删除 part；若进程被强杀，目录里只剩 part。比对器把 part 合并出来是为了**让人看见捕到了什么**，但**只有 part = 这一轮没跑完**，一律记 `SNAPSHOT_INCOMPLETE` 并强制 `INCONCLUSIVE` —— 绝不因为合并出的记录恰好相等就判绿。
- **崩溃语义**：sidecar 先写、记录后写（先文件后引用），保证不会出现"记录指向不存在的正文"；反向残留（孤儿 sidecar）由比对器忽略并计数。

---

## 5. 配置设计

### 5.1 开关与参数

| 配置键 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `api.migration.enabled` | boolean | `false` | 总开关。false = 不采集、不落盘、不出报告。 |
| `api.migration.mode` | enum | `COMPARE` | `COMPARE` 只出报告；`ENFORCE` 有 ERROR 时非零退出。 |
| `api.migration.runId` | string | 空 | 为空则按 §4.3 生成。 |
| `api.migration.role` | enum | `AUTO` | `AUTO` / `BASELINE` / `CANDIDATE`，仅用于报告与产物目录命名。 |
| `api.migration.array.order.sensitive` | boolean | `true` | false = 数组按多重集比较。 |
| `api.migration.body.mode` | enum | `SIDECAR` | `SIDECAR` 正文落旁路文件（默认）；`INLINE` 正文写进 JSON（仅小响应、排障用）。 |
| `api.migration.body.max.bytes` | int | `0` | `0` = 不限制。**>0 时超限不再截断，而是把该 API 判 `INCONCLUSIVE` 并记录 `BODY_OVER_LIMIT`**（见 §8.2）。 |
| `api.migration.preview.bytes` | int | `256` | 报告里展示的正文预览长度（只影响展示，不参与比较）。 |
| `api.migration.flush.records` | int | `200` | 分片 flush 阈值。 |
| `api.migration.volatile.fields` | list | 见 §8.4 | 头部易变字段追加项（不删内置）。 |
| `api.migration.volatile.json.paths` | list | 见 §8.4 | 正文内易变字段 JSON path 追加项。 |
| `api.migration.ignore.paths` | list | 空 | **完全不参与裁决的差异路径**（逗号分隔，支持 `*`）。命中记 `IGNORE`：进明细、进"all field differences"，但不进 blocking / warning 计数，也不影响 verdict。 |
| `api.migration.cookie.compare` | enum | `STRUCTURE` | `STRUCTURE` 只比属性名集合；`NONE` 完全跳过 Cookie 值比较。 |
| `api.migration.failure.on.missing` | boolean | `true` | 只在一轮出现的 API 是否记 ERROR。 |
| `api.migration.key.mode` | enum | `CASE_STEP` | 稳定键是否包含用例/步骤维度，见 §7.2。 |

**易变字段与忽略路径是两件事**，不要混用：`volatile.*` 表示"值确实会变、但业务上可接受"，仍然出差异、降为 WARN、影响 verdict（`PASS_WITH_WARN`）；`ignore.paths` 表示"这个字段不参与比对"，连 WARN 都不算。前者用于 `Date` / `X-Request-Id`，后者用于断言无关字段（外部生成的 id、分页游标、金额这类另有独立校验的字段）。

`ignore.paths` 的匹配规则（大小写不敏感，`MigrationIgnorePaths`）：

| 写法 | 含义 |
|---|---|
| `response.headers.content-length` | 精确匹配该路径 |
| `response.body` | 前缀匹配：该方法下所有正文差异都忽略 |
| `date` | 不带点的模式按叶子名匹配任意层级，等价于 `*.date` |
| `response.body.items[*].amount` | `*` 通配任意字符，可跨段 |

生效的忽略路径会原样写进 `migration-report.json` 的 `effective.ignoredPaths`、并渲染成报告比对表上方的 `IGNORED PATHS` 条，附"共有 N 处字段差异被排除在裁决之外"，避免"这里为什么没比"无从解释。

所有键登记到 `ConfigRegistry`（共 16 个，含 §5.1 表内 14 个与 `body.max.bytes` / `compare.node.budget`），**不另设迁移配置门面类**：读取直接用注册表的类型化入口 `booleanValue() / stringValue() / intValue() / listValue() / enumValue(Class, fallback)`，语义枚举（`Role` 归 sink，`Mode` / `KeyMode` 归 comparator）留在各自消费点。理由：门面类只会把 16 条键镜像一遍，再叠一层与注册表同构的解析逻辑，属于重复定义。

读取必须走 `ConfigReader` 的层序（系统属性 → 环境变量 → 配置文件 → 注册表默认值），不得改用 `ApiFrameworkConfig`——它读 `ConfigFactory.parseFile` 快照，不认 `-D`，会让 §5.2 的假绿回归。

访问器落在 `pw-core` 而非 `pw-api-core`：采集侧（`pw-api-core`）与比对侧（`pw-reports`）必须读到**同一套**开关默认值，而 §12.3 的 I7 禁止 `pw-reports` 依赖 `pw-api-core`。键本来就登记在 `pw-core`，访问器跟着键走，依赖方向才不出现反向边。

### 5.2 读取层必须用 `ConfigReader`

`ApiFrameworkConfig.config()` → `ConfigProvider.getConfig()` → `loadConfigFile()` → `ConfigFactory.parseFile(file).resolve()`（`ConfigProvider.java:275-282`）。`parseFile` **不合并 JVM 系统属性**，per-thread 快照里也没有。所以：

- 迁移配置一律 `ConfigReader.getProperty(key)` / `ConfigReader.resolve(key, default)`，走 `SYSTEM_PROPERTY → ENV → 配置文件 → 默认值`。
- 禁止 `ApiFrameworkConfig` 承载迁移开关。v1 的 CI 示例用 `-Dapi.migration.enabled=true`，若走 `ApiFrameworkConfig` 会静默读到 `false`，两轮都不采集、比对器拿到空快照、流水线照样是绿的——这是必须堵住的假绿。

### 5.3 注入方式与失败可见性

- 环境变量：`API_MIGRATION_ENABLED=true`、`FULL_HOST_URL=https://new-host`。
- 系统属性：`-Dapi.migration.enabled=true`、`-DFULL_HOST_URL=https://new-host`（经 `ConfigReader` 的系统属性层生效）。
- **启动自检**：`enabled=true` 时，在第一份快照头部写入 `effective` 段（只写"是否启用/模式/角色"，不写 Host 与来源）；`enabled=false` 而 `FULL_HOST_URL` 非空时打一条 WARN（说明"覆盖生效但没有迁移采集"），避免误以为做了比对。
- `FULL_HOST_URL` 为**空白串**（`"  "`）时按未设置处理并 WARN：`APIResources` 只判 `null` / `isEmpty()`，空白串会被当成 Host 使用，这是既有隐患，迁移侧必须显式拦一道。

### 5.4 行为矩阵

| `enabled` | `FULL_HOST_URL` | 行为 | verdict |
|---|---|---|---|
| false | 未设置 | 现状：各 API 用配置默认 Host，无迁移产物 | 不适用 |
| false | 已设置 | 覆盖生效（本来就存在）；不采集、不出报告，WARN 提示 | 不适用 |
| true | 未设置 | 两轮同 Host，比对必然"无差异" | `INCONCLUSIVE`（禁止 PASS） |
| true | 已设置 | 标准两阶段比对 | 按差异等级 |

---

## 6. 采集模型

### 6.1 字段清单

证据 DTO `ApiCallEvidence`（新增，`pw-core/common/reporting`）字段来源：`Entity` 全字段 + `ApiOperationRecord` 的 `method/url/status/error/elapsedMs/kind`，另加采集元数据。

| 组别 | 字段 | 快照 | 比较 | 展示 |
|---|---|---|---|---|
| 标识 | `caseId`, `stepId`, `occurrenceIndex` | 是 | 组成稳定键 | 是 |
| 标识 | `entityName`, `method`, `basePath`, `endpoint`, `url`, `kind` | 是 | 键 + 元数据 | 是 |
| Host | `baseUri` | 是 | 不参与逐条 diff（只在报告顶层 `evidence.hosts` 记一次） | 是 |
| 请求头 | `requestHeaders` | 是 | 排序后 | 是 |
| 路径/Query/Form | `pathParams`, `queryParams`, `formParams` | 是 | 排序后 | 是 |
| Cookie | `cookies`, `responseCookies` | 是 | 按 §8.5 结构比较 | 是 |
| 请求体 | `requestBody`（sidecar 引用 + sha256 + bytes + preview） | 是 | 按 §8.2 | 是 |
| 状态 | `responseCode`, `status`, `error` | 是 | 是 | 是 |
| 响应头 | `responseHeaders` | 是 | 排序后 | 是 |
| 响应体 | `responseBody`（同请求体结构） | 是 | 按 §8.2 | 是 |
| 代理 | `proxyHost`, `proxySchema`, `proxyPort` | 是 | 只展示 | 是 |
| 性能 | `elapsedMs` | 是 | 不判错 | 是 |
| 采集元数据 | `captureError`, `bodyTruncated`, `bodyOverLimit` | 是 | 影响 verdict | 是 |

明确排除：`Entity.validatableResponse`（不可序列化，且是运行期对象引用）、`Entity.apiRequestResponseLogsEnabled`（布尔开关，不是调用数据）。

`baseUri` 不做逐条比较的理由：两轮 Host 不同正是迁移的**正常状态**，若按 `FIELD_MISMATCH` 记，每条 API 都会 FAIL，真正的契约差异会淹没在噪音里。"覆盖是否生效"由报告顶层 `evidence.hosts.{baseline,candidate,changed}` 一次性给出，"两轮同 Host"由 `SAME_HOST` 单独判定（§8.5）。

### 6.2 采集分层（v2 核心）

```
AbstractRestJob.reportApiOperation
  └─ if (ConfigRegistry.API_MIGRATION_ENABLED.booleanValue())   ← 关闭时零开销
       ApiEvidenceEmitter.emit(entity, spec, response, method, caseId, stepId)
         └─ ReportingBridge.recordApiEvidence(evidence)   ← pw-core 接口，default no-op
              └─ MigrationEvidenceSink (pw-reports)        ← 唯一实现
                   ├─ ScrubGate.scrub(evidence)
                   ├─ BodySidecarStore.write(...)
                   └─ SnapshotPartWriter.append(...)
```

- `pw-api-core` 只做三件事：判断开关、组装 DTO、交给桥。**不引用 `ScrubGate`、不拼路径、不写文件。**
- `MigrationEvidenceSink` 在 `pw-reports`，与 `ReportingBridgeImpl` 同一层；`ReportingBridge` 新增方法的默认实现是 no-op，保证纯 API 工程（不带 `pw-reports`）编译不受影响。
- 采集异常（序列化失败、磁盘满）**不得改变被测 API 的断言结果**：`Sink` 内部捕获并累加 `captureError` 计数，写进快照头部；比对器据此把整体 verdict 降为 `INCONCLUSIVE`。

### 6.3 与日志开关的关系

`api.request.response.logging.enabled` 控制日志输出（默认 false，SEC-1）。迁移采集是独立证据通道：日志开关关闭时仍工作；两路各自脱敏、不复用缓冲区；采集正文同样过 `ScrubGate`，不因绕过日志开关而降低安全基线。

---

## 7. 稳定键与配对

### 7.1 键的组成

```
stableKey = caseId + "|" + normalize(entityName) + "|" + upper(method) + "|"
            + normalize(basePath) + "|" + normalize(endpoint) + "|" + occurrenceIndex
```

- `caseId`：Cucumber scenario 名（无 scenario 上下文时取测试方法名，再退化为 `-`）。**这是 v2 新增维度**，解决"同一实体在一个测试类里被多个用例调用"时的键碰撞。
- `normalize`：去前后斜杠、压缩重复 `/`、路径参数占位符统一为 `{name}`（`/users/1` 与 `/users/2` 归一到同一 API）。
- `occurrenceIndex`：同一 `(caseId, entity, method, basePath, endpoint)` 内的调用序号，从 0 起。

### 7.2 配对策略

| `key.mode` | 键 | 适用 |
|---|---|---|
| `CASE_STEP`（默认） | 含 `caseId` + `occurrenceIndex` | 用例可重复执行、顺序稳定，配对最严格 |
| `API_ONLY` | 不含 `caseId`，`occurrenceIndex` 置 0 | 同一 API 在多用例被调用，按"API 级多重集"比较 |

- 两轮次数不同 → `OCCURRENCE_MISMATCH`，按 `failure.on.missing` 定级。
- 同一轮内同键多条且 `url` 不同 → `UNSTABLE_KEY` 警告，提示改用 `API_ONLY` 或补唯一标识。
- **并行安全**：`occurrenceIndex` 在同一 `(caseId, key)` 内自增，跨用例天然隔离；即使 scenario 并行乱序，同用例内的序号也是确定的。这是把 `caseId` 放进键的真实收益。

### 7.3 不可配对情形

- 任一快照缺失 / 无法解析 → `SNAPSHOT_UNAVAILABLE`，verdict `INCONCLUSIVE`。
- 只有 part、没有 `snapshot.json` → `SNAPSHOT_INCOMPLETE`，verdict `INCONCLUSIVE`（记录仍合并展示；"分片合并成功"不等于"这一轮跑完了"）。
- 两轮 `baseUri` 相同 → `SAME_HOST`，verdict `INCONCLUSIVE`（§5.4）。
- 证据头部 `captureError > 0` → 整体 `INCONCLUSIVE`（证据不完整，不允许判 PASS）。

---

## 8. 规范化与比对规则

### 8.1 排序规则（G4 核心）

| 数据类型 | 规则 |
|---|---|
| `Map<String,String>`（Header/Query/Form/Path） | 键排序（Header 名先小写），值大小写保留；输出用 `TreeMap` |
| JSON Object | 递归按键排序；`null` 与缺失统一为 `ABSENT` |
| JSON Array | 默认保序逐元素；`array.order.sensitive=false` 时元素规范化字符串后排序做多重集比较 |
| 数值 | `BigDecimal.stripTrailingZeros()` 比较（`1` == `1.0`）；布尔与字符串保持类型区分 |
| 空白 | 字符串去首尾空白；内部空白保留 |
| 空集合 / null | 统一视为"空" |

### 8.2 正文比较（不截断）

1. 采集阶段：正文**完整**写 sidecar（`bodies/<sha256前16位>.req|.resp`），记录里只留 `sha256` / `bytes` / `preview`（预览长度由 `preview.bytes` 控制，**只用于展示**）。
2. 比较阶段：从 sidecar **流式**读取，按 `Content-Type` 选解析器：
   - JSON → Jackson 流式解析 + §8.1 规范化，逐节点比较，差异定位到 JSON path（如 `response.body.items[3].amount`）；
   - XML / 表单 / 纯文本 → 去 BOM、`\r\n → \n`、去首尾空白后逐行比较，差异定位到行号与列偏移；
   - 二进制（`Content-Type` 非文本） → 只比 `sha256` + `bytes`，差异记 `BODY_BINARY_MISMATCH`。
3. `body.max.bytes > 0` 且单侧超限：**不截断**，标记 `bodyOverLimit=true`，该 API verdict 降为 `INCONCLUSIVE`，差异项记 `BODY_OVER_LIMIT`（WARN 级但参与 INCONCLUSIVE 判定）。默认 `0` = 不限制。
4. 内存策略：比较器按 `api.migration.compare.node.budget`（默认 200k 节点）限制单次解析规模；超预算不静默 PASS，而是记 `BODY_COMPARE_BUDGET_EXCEEDED` 并降 `INCONCLUSIVE`。
5. 报告展示：`body` 节点固定含 `sha256` / `bytes` / `preview` / `sidecar`；`INLINE` 模式下额外写 `text`。

### 8.3 敏感与掩码的相互影响（v2 新增）

`ScrubGate` 对 `Cookie` / `Set-Cookie` 头**整值掩码**，对 `cookies` / `responseCookies` 也是整值掩码。结果是两侧都是 `*****`，任何 Cookie 属性差异（`Domain` / `Path` / `SameSite` / `HttpOnly` / `Max-Age`）都不可见。

处理口径（二选一，本方案取 A）：

- **A（默认 `cookie.compare=STRUCTURE`）**：采集侧对 Cookie 额外保留**属性名集合与属性布尔位**（不含值），比对只比结构；`Set-Cookie` 头同样只比属性名。差异记 `COOKIE_STRUCTURE_MISMATCH`（ERROR），值差异不出现。
- B（`cookie.compare=NONE`）：完全跳过 Cookie 比较，报告里标注"Cookie 不在本期范围"。

无论哪种，**不得**为了比对而关闭 `ScrubGate` 的 Cookie 掩码。

### 8.4 易变字段白名单

头部内置：`Date`、`Server`、`Host`、`x-request-id`、`X-Request-Id`、`traceparent`、`X-Trace-Id`、`elapsedMs`、`proxy*`。

正文内置 JSON path（v2 新增，缺了它上线即 WARN 洪水）：`$..timestamp`、`$..time`、`$..traceId`、`$..requestId`、`$..nonce`、`$..serverTime`。

头与正文**共用**头部这份名单（`volatile.fields`）：回显类接口（如 `/api/headers`）会把 `Host`、`Date` 原样写进 JSON 正文，两轮 base URL 不同（`127.0.0.1` vs `localhost`）时 `response.body.Host` 若只判 `ERROR`，每条回显接口都会 FAIL，真正的回归被噪音淹没。因此正文叶子名命中头部名单时同样降为 `VOLATILE_DIFFERENT`（WARN）。

- 白名单命中记 `VOLATILE_DIFFERENT`（WARN），展示两侧实际值（已脱敏），不进 ERROR 计数。
- 只允许追加（`volatile.fields` / `volatile.json.paths`），不允许删除内置项。
- 两侧都是 `*****` 视为相等。

### 8.5 差异类型与等级

| 类型 | 触发 | 等级 |
|---|---|---|
| `STATUS_MISMATCH` | `responseCode` 不同 | ERROR |
| `FIELD_MISMATCH` | 非白名单字段值不同 | ERROR |
| `FIELD_MISSING` / `FIELD_EXTRA` | 一侧有、一侧没有 | ERROR |
| `BODY_MISMATCH` | 规范化后正文不同 | ERROR |
| `BODY_BINARY_MISMATCH` | 二进制摘要或长度不同 | ERROR |
| `COOKIE_STRUCTURE_MISMATCH` | Cookie 属性集合不同 | ERROR |
| `VOLATILE_DIFFERENT` | 白名单字段不同 | WARN |
| `OCCURRENCE_MISMATCH` | 同键调用次数不同 | ERROR（`failure.on.missing=true`） |
| `API_MISSING` / `API_EXTRA` | 某 API 只在一轮出现 | ERROR（同上） |
| `SAME_HOST` | 两轮 `baseUri` 相同 | WARN + `INCONCLUSIVE` |
| `BODY_OVER_LIMIT` / `BODY_COMPARE_BUDGET_EXCEEDED` | 正文超限 / 超预算 | WARN + `INCONCLUSIVE` |
| `CAPTURE_ERROR` / `SNAPSHOT_UNAVAILABLE` / `SNAPSHOT_INCOMPLETE` | 证据不完整 | `INCONCLUSIVE`（INFRA） |

**verdict 枚举唯一口径**：`EQUAL` → `PASS_WITH_WARN` → `FAIL` → `INCONCLUSIVE`（后者优先级最高，任何"证据不完整/不可比"都压过前两者）。`ENFORCE` 只对 `FAIL` 与 `INCONCLUSIVE` 非零退出；`COMPARE` 一律 0。

---

## 9. 报告设计

### 9.1 产物

| 产物 | 格式 | 用途 |
|---|---|---|
| `<runId>/<role>/run.json` | UTF-8 JSON（schema 3.0） | 单轮执行事实：runId / role / host / 时间窗 / 时长 / 记录数 / caseSource / cases[]，报告的两轮概览就取自这里 |
| `<runId>/<role>/snapshot.json` | UTF-8 JSON | 该轮全部 API 记录（比对输入） |
| `migration-report.json` | UTF-8 JSON（schema 3.0） | CI 归档、机器消费、门禁输入 |
| `migration-report.html` | FreeMarker 模板 + `assets/report-v2.css` | 人工复核、流水线附件 |

HTML 与总览页、per-feature 页共用同一套模板栈：模板 `templates/migration-report.ftl`，样式 `assets/report-v2.css`（`StaticAssets.copyAssets(outDir)` 拷贝到输出目录），构件复用 `.topbar / .kpis / .kpi / .card / .tbl / .badge`，因此本地打开时与 `index.html` 同一观感；页面级 `<style>` 只补差异级配色与并排正文面板两处增量。`email-report` 那种"全部样式内联"的做法**不适用**——那份限制来自邮件客户端不加载外部 CSS，迁移报告是本地/CI 产物。

### 9.2 JSON 结构

```json
{
  "schemaVersion": "3.0",
  "generatedAt": "2026-12-15T10:35:00Z",
  "mode": "COMPARE",
  "configFingerprint": "sha256:...",
  "effective": { "enabled": true, "mode": "COMPARE", "role": "AUTO", "keyMode": "CASE_STEP" },
  "evidence": { "captureError": 0, "snapshotComplete": true,
                "runs": {
                  "baseline":  { "runId": "20261215-103000-18412", "role": "BASELINE",  "records": 128, "snapshotComplete": true,
                                 "host": "https://old-host", "startedAt": "...", "finishedAt": "...", "durationMs": 6012,
                                 "caseSource": "EVIDENCE", "cases": [ { "caseId": "deposit", "status": "PASSED", "apiCount": 12 } ] },
                  "candidate": { "runId": "20261215-111500-20733", "role": "CANDIDATE", "records": 128, "snapshotComplete": true,
                                 "host": "https://new-host", "startedAt": "...", "finishedAt": "...", "durationMs": 6270,
                                 "caseSource": "REPORT_BUS", "cases": [ { "caseId": "deposit", "status": "PASSED", "apiCount": 12 } ] }
                },
                "hosts": { "baseline": "https://old-host", "candidate": "https://new-host", "changed": true } },
  "summary": { "totalApis": 128, "equal": 120, "withError": 5, "withWarnOnly": 2, "inconclusive": 1, "verdict": "FAIL" },
  "apis": [
    {
      "stableKey": "deposit|payment|POST|/api|/orders|0",
      "caseId": "deposit",
      "entityName": "payment",
      "method": "POST",
      "basePath": "/api",
      "endpoint": "/orders",
      "occurrenceIndex": 0,
      "verdict": "FAIL",
      "baseline": {
        "method": "POST", "url": "https://old-host/api/orders", "baseUri": "https://old-host",
        "startedAt": "...", "finishedAt": "...", "elapsedMs": 231,
        "request": { "headers": { "Content-Type": "application/json" }, "pathParams": {}, "queryParams": {},
                     "formParams": {}, "cookies": {}, "body": { "sha256": "sha256:...", "bytes": 8421, "preview": "{\"amount\":100}", "sidecar": "bodies/ab12.req" } },
        "response": { "responseCode": 200, "headers": {}, "cookies": {},
                      "body": { "sha256": "sha256:...", "bytes": 1520, "preview": "{...}", "sidecar": "bodies/cd34.resp" } }
      },
      "candidate": { "...": "同结构" },
      "baselineRequestBody":  "{\"amount\": 100}",
      "candidateRequestBody": "{\"amount\": 100}",
      "baselineResponseBody": "{ ... }",
      "candidateResponseBody": "{ \"amount\": 108 }",
      "diffs": [
        { "path": "response.body.amount", "type": "BODY_MISMATCH", "level": "ERROR",
          "baseline": "100", "candidate": "108" },
        { "path": "response.headers.date", "type": "VOLATILE_DIFFERENT", "level": "WARN" }
      ]
    }
  ]
}
```

- `configFingerprint`：非敏感生效键的摘要（**排除** `FULL_HOST_URL` 值本身）。
- 报告**不存在** `overrideApplied` / `hostSource` / `candidateHost` / `fullHostUrl` 等来源字段。
- `evidence.runs.{baseline,candidate}`（3.0 新增）：一轮的**执行事实**——`runId / role / host / startedAt / finishedAt / durationMs / records / snapshotComplete / caseSource / cases[]`，用来回答"这一轮何时开跑、跑在哪、跑了多少、case 边界哪来的"。
- `caseSource` 取值 `REPORT_BUS` / `EVIDENCE`：只有真收到 `ReportBus` 事件（`MigrationRunListener`）才记 `REPORT_BUS`，否则退回快照推断的 `EVIDENCE`，不假装有 case 边界。
- 每个 API 记录都包含 §6.1 全部字段类别，空值以空对象表示，不省略字段组。
- `*RequestBody` / `*ResponseBody`（3.0 新增）：从 sidecar 摘出的正文原文，只随**报告**走，供 HTML 直接展示请求 payload 与响应体；单侧上限 16384 字符，超限截断并追加 `… [truncated at N chars]` 标记，不静默丢。
- `schemaVersion` 3.0：在 2.0 基础上增加 `evidence.runs`、记录级 `startedAt/finishedAt` 与四个正文回填字段；比对依然逐段看 `request.headers / pathParams / queryParams / formParams / cookies / body` 与 `response.responseCode / error / headers / cookies / cookieAttributes / body`，**不做整条记录 JSON 的全量 diff**。

### 9.3 HTML 视图

整页沿用框架既有报告的设计体系（共用 `assets/report-v2.css`：三栏 `.topbar`、`.kpis` 白卡 + 左侧 4px `--c` 色条、`.card` + `h3 .icon` 蓝点标题、`.tbl` 灰字表头 + 2px 下边线、`.badge` 胶囊、`.btn.sm`），模板只写自己的排版补充，不另起色板、不改主题变量。信息架构按**一条主线**组织，同一事实只出现一次：顶栏（schema / mode / 生成时刻 / 两侧 runId）→ **六格 KPI**（Verdict / APIs compared / Blocking / Volatile / Equal / Inconclusive，各带色条与副标注）→ **Two rounds 卡**（每轮一行：role 徽标 + runId；Host 独占一行给 `nowrap` 胶囊，Wall / Records / Window 三格并排）→ **Cases 卡**（表格：Case / Test / Blocking / Volatile / Verdict / Open，表头内嵌两个筛选 `select` + `N / M` 计数 + Reset）→ **行内展开**（两轮 `test` 状态与 runId/host + 接口清单）→ **点开接口的逐字段对照**（JSON 整块左右对看）。

上一版把同一批接口画了三处（两轮 `run detail` 表 + 独立 `API comparison` 卡 + 总览），读者要来回拼才能回答"这条接口变了没有"。现在 `run detail`、`Round overview`、`API comparison` 三块全部取消：两轮事实压成一条卡内两条事实行，接口只在这一张表里出现一次。

**第一维度是 case，不是 endpoint**：一条用例一行（`tr.case-row`），第一格写 case 名（`.cname`，11px 等宽，一行显示）与副行 `.csub`（`12 APIs`）；随后依次是 `Test`（用例自身状态）、`Blocking` / `Volatile` 计数、比对结论、`Open →` 展开。表格用 `table-layout:fixed` + 定宽列（Test 62 / 计数 58 / Verdict 100 / Open 72），case 名才不会被其余列挤到折行；case 行各格 `vertical-align:top`，让控制项与 case 名落在同一视觉行。case 名取 `runs.*.cases[].scenario`（Cucumber 场景名），没有场景名时退回 `caseId`（JUnit/TestNG 由用例显式绑定的名字），两者都没有时才显示 `uncased`。为什么不是按接口平铺：一条用例会打多个接口，按接口排会把不同用例的同类调用混在一起，读者无法回答"哪条用例里哪个接口变红了"。筛选不匹配的行直接隐藏，其 det 行一并收起。

**用例状态与比对结论分成两种表达**，绝不共用一枚徽标、也不共用形状：用例自身的 `test PASSED / FAILED / SKIPPED` 用**方形小签**（`.chip-test`：`border-radius:4px`、1px 描边、9.5px 大写字距、白底微染），独占 `Test` 列，并同样出现在展开后的两轮事实里；两轮比对结论 `EQUAL / PASS_WITH_WARN / FAIL / INCONCLUSIVE` 用**圆角胶囊**（`.badge.v-*`，淡底 + 细描边）留在 `Verdict` 列。方签 vs 胶囊 = 用例跑成什么样 vs 接口变了没有，形状即语义。这样"用例跑挂了"与"接口变了"不会互相冒充——采集用例 `FAILED` 完全可能是它自己的断言口径，与迁移是否存在阻塞差异无关。

接口行**不用固定列宽的表格**，而是两行文本块（`.api`，`grid-template-columns:minmax(0,1fr) 146px`）：第一行 `METHOD / path`（发生序号 > 0 时追加 `#n`）；第二行本身又是一层四列栅格 `minmax(0,1fr) 14px minmax(0,1fr) auto`，`base 200 · 21 ms · 153 B` 与 `cand …` 各占等宽列、中间一个 `→`，`Δ time` 右对齐——整列接口的 base / cand 起跑位置因此纵向对齐；右侧固定 146px 一列跨两行放 verdict 徽标 + `N diffs`。≤780px 时 `.api` 退成单列、verdict 落到第三行横排。为什么退掉表格：报告常在 700px 宽的侧栏里看，五列固定宽度会让 `BASELINE · R1-BASELINE` 表头叠字、Δ 列折行；两行块在 640px 下也不溢出、不需要横向滚动。

**界面上不出现内部枚举**：`EQUAL` / `PASS_WITH_WARN` / `FAIL` / `INCONCLUSIVE` 只活在 CSS 类（`.v-*`、`.r-*`）、`data-verdict` 与筛选值里；给人看的一律是 `MigrationHtmlRenderer.verdictLabel()` 翻出的人话——`No drift` / `Minor drift` / `Blocking drift` / `Not comparable`。首页 KPI 首格标签是 `Overall`（不是 `Verdict`），`Cases` 表头对应列是 `Comparison`（不是 `Verdict`），筛选项也按人话写（`All results` / `Blocking drift` / …）。理由：`PASS_WITH_WARN` 是比对引擎的返回值，不是用户要读的结论；连字符堆在一起既不表意也压不住版面。
**4xx / 5xx 只当观测值**：状态码用中性灰胶囊（`.code`），不按失败染色——迁移场景里 401 / 500 往往正是用例期望的结果，染色会让读者误以为接口坏了。行级状态只体现在左边 3px 内阴影细条（`.r-FAIL` / `.r-INCONCLUSIVE` / `.r-PASS_WITH_WARN`），不整行铺色。

点接口块展开明细（`.api-fields` 区块），**没有卡片头**——点开就是字段对照表本身：

- 表头是 `Field | baseline · <baselineRunId> | candidate · <candidateRunId>`（`.field-tbl thead`，10px 大写灰字），一眼看清左右两列分别是哪一轮。
- 正文是 `table.tbl.field-tbl` + `colgroup`（`180px | 1fr | 1fr`）：**标签格灰底等宽加粗**，**两个值格白底**，候选格左侧一条竖线；行间 1px 实线，悬停转极浅蓝。
- 明细**不重复接口块已经给出的信息**：`method` + `path` 就是接口块的主键（`stableKey` 里带着，变了就配不上对），因此没有 `request line` 分区；完整 `url` 与起跑时刻收进明细底部的 `Facts` 三格（标签 / 两侧 `url` + `started`），只在展开时才看得到。
- **两列数据之间始终有一条竖线**：每个字段行都渲染三格（标签 / 基线 / 候选），候选格左侧 1px 竖线，相同值的行候选格留空，因此竖线从列头贯到卡片底部，不会只在有差异的行上出现断口。
- **两侧相同的字段只写一次值**（写在基线格里）；不同的字段左右各自成格，横向位置严格对齐，便于逐行扫读。
- 每个语义分区是一条通栏 `.sec-row`（10px 大写灰字，左侧分区名；有变更时紧跟数字计数与 `diff` 徽标，有忽略时另给 `N ignored`）；**未变更就不写任何状态字样**（不打 `identical` / `differs` / `changed`）。
- 请求头 / 响应头 / JSON 正文**整块按 JSON 对象左右对看**（`.jsonpair` 跨三列、内部 50/50 两栏）：按节点自身顺序输出"一行一处标点"的 JSON 文本，变更行琥珀底 + 左侧可视线、缺失/新增行淡红、被忽略行降饱和度。正文不再拆成 `accounts[0].username` 这样的扁平行——嵌套结构和字段顺序都保留下来，读者按行逐个比即可。JSON 块不设 `max-height`：两块各自带滚动条会互相打架，整块交给页面滚。
- 非 JSON 正文退回原文比对，两侧原文收进 `<details class="raw">` 折叠区。
- 只有变更才染色，且**整行染色**：`tr.st-CHANGED` 的标签格 `#fbeed4`、值格 `#fffaf0`、候选格 `#fff4e0` + 左侧 2px 琥珀条；`MISSING` / `EXTRA` 整行（含标签格）淡红底；`IGNORED` / `INFO` 仅降饱和度并挂 `ignored` 小签。未变更行保持白/灰本色。
- **两侧都没采到的分区整条不渲染**：不出现 `not captured` 名目，也不罗列 `query parameters, path parameters, form parameters, request headers, request payload` 这些分区名——"这条调用本来就没有这些参数"不是差异，列出来只会让读者自己去猜哪些字段真的比了。分区只在至少有一侧采到数据时出现；某一侧整轮缺席时，明细顶部给一条 `.absent` 提示。
- 字段在分区内**按快照里的原始顺序排列**（基线先出、候选独有的键追加在后），不按名字排序：`accounts[0].username / password / env / role / profile / displayName` 这类字段自带业务顺序，排序会把它打散。分区本身按固定顺序（query / path / form → 请求头 → 请求正文 → 响应状态 → 响应头 / cookie → 响应正文），同一 API 每次生成的顺序一致，可直接对照。

| 分区 | 内容 |
|---|---|
| Query parameters / Path parameters / Form parameters | 按名合并两侧，逐行标 SAME / CHANGED / MISSING / EXTRA |
| Request headers | 同上；两侧都没采到时整条不渲染；整块按 JSON 对象左右对看 |
| Request payload | 两侧都能解析成 JSON 时整块按 JSON 对象左右对看、变更行标色，另附两侧原文（`<details>` 展开）；只有两侧都采到 JSON 才走块级，否则退回原文比对 |
| Response status | `code` 一个字段，左右并列 |
| Response headers / cookies | 按名合并比较；整块按 JSON 对象左右对看（`date` 等易变字段落 WARN，配了 `ignore.paths` 的落 IGNORED） |
| Response body | 同 Request payload 口径 |
| all field differences | 折叠区保留 `path / type / level / baseline / candidate` 全量差异（含 `IGNORED`），供审计 |

命中 `api.migration.ignore.paths` 的字段：值照实展示、行标 `IGNORED` 并置灰，不计入分区的 `changed`，行级汇总显示为 `N diffs · M ignored`。

明细默认收起（CSS `display:none`），无 JS 时也不会铺满页面；所有动态文本走模板 `?html` 转义。布局约束：字段行栅格子项统一 `min-width:0`，长 URL、长 header 值在值列内换行而不是把卡片撑破；对照表不设 `min-width`，靠两行式结构自适应窄窗。

正文字段的 `changed` 计数取自字段行本身（`addRow` 累加），不再在分区收尾时用局部变量覆盖——否则两侧正文不同也会渲染成 `identical`（`MigrationHtmlContractTest#marksChangedBodyField` 守着这条）。

正文字段（`preview` / `bytes` / `sidecar`）按 §7 口径展示，`sidecar` 为同目录相对路径，离线可打开。

#### 9.3.1 只有一轮采到时退化成执行清单

判据是**整轮** `runs.<side>.records == 0`（即那一轮根本没跑成/没写记录），不是逐接口看两侧是否齐备：单条接口在某一轮缺席仍然是"比对差异"，照旧标 `not captured in the <side> round`。

一旦 `compare == false`，报告不再假装自己在比对：

- KPI 从六格换成四格 `APIs captured / Cases failed / Records / Capture errors`（没有 verdict、没有 blocking/volatile 这些只能由对照产生的计数），顶栏的 `schema 3.0 · COMPARE` 改写成 `· single round`；
- `Two rounds` 卡换成 `Capture` 卡，副标题直接写 `single round · nothing to compare`，只列采到的那一轮 Host / Wall / Records / Window；
- `Cases` 表只剩 `Case / APIs / Test / Open` 四列，副标题是 `what the test called, one row per case`；
- 接口行改 `.api.single` 单列：`METHOD / path` + `code · elapsed · bytes`，没有 base/cand 对照、没有 Δ、没有 verdict 徽标；
- 明细表换成两列 `Field | value · <runId>`，JSON 块只渲染存在的那一侧，`Facts` 只剩该轮 url/started。

渲染器侧由 `MigrationHtmlRenderer.singleSideMarks()` 统一抹掉差异标记（分区 `changed=false`、字段行 `state=SAME`、JSON 行不加类、`diffCount/ignoredCount=0`、`verdict` 清空），避免单轮页面上出现满屏琥珀/红——那些颜色只在有对照时才有意义。契约由 `MigrationHtmlContractTest#degradesToOneRoundWhenOnlyOneSideCaptured` 守着（含"不得出现 `badge v-` / `PASS_WITH_WARN` / `Blocking`"的反向断言）。
### 9.4 明确不输出

覆盖来源、未脱敏的 Header / Cookie / 参数 / 正文、原始 `FULL_HOST_URL` 值（只在已过 `ScrubGate` 的 `baseUri` / `url` 里出现）、堆栈中的系统内部路径。

---

## 10. 脱敏、安全与合规

### 10.1 单一闸门

所有迁移证据落盘前必须经 `ScrubGate.scrub(ApiCallEvidence)`（新增重载，与 `scrub(ApiOperationRecord)` 共用规则表）。规则与现有报告一致：敏感头全匹配掩码；query/form 参数名含 `token/sig/signature/key/secret/password/pwd/code/state` 掩码；Cookie 整值掩码；`Bearer` / JWT / `sk-` / 长 base64 按模式掩码；`pw.report.scrub.extra-patterns` 生效。

**禁止**迁移模块自行实现另一套脱敏，或把原始证据摘要之外的任何内容直接写盘。

### 10.2 正文策略

| 配置 | 落盘 | 比较 | 适用 |
|---|---|---|---|
| `SIDECAR`（默认） | 脱敏正文写 sidecar，记录留 `sha256/bytes/preview` | 流式读 sidecar | 常规 CI、长期归档 |
| `INLINE` | 脱敏正文写进 JSON | 同 | 小响应、排障期 |

两种模式比较口径完全一致（都基于完整脱敏正文），差别只在报告体积。

### 10.3 治理

- 产物按 `runId` 归档，与 commit、suite 版本、`configFingerprint` 绑定，可回溯。
- 保留期：JSON / HTML 与现有报告一致；含 sidecar 正文的目录默认更短（建议 ≤14 天），`INLINE` 视同正文产物。
- 访问控制：归档目录权限对齐现有报告目录；含正文的产物不进公共 artifact 仓库。
- 审计：`enabled` false→true、`mode` COMPARE→ENFORCE、`body.mode` SIDECAR→INLINE 均需变更记录；`ConfigReader` 的"键@来源层"上报已覆盖 `ConfigRegistry` 登记键，迁移键一律登记。

---

## 11. CI 集成

### 11.1 流水线示例

```yaml
stages: [migration-baseline, migration-candidate, migration-compare]

migration-baseline:
  script:
    - mvn -B test -Dapi.migration.enabled=true -Dapi.migration.role=BASELINE
  variables:
    FULL_HOST_URL: ""            # 空串按未设置处理（框架判 null/isEmpty）
  artifacts:
    paths: [target/report/migration/**/baseline/**]

migration-candidate:
  script:
    - mvn -B test -Dapi.migration.enabled=true -Dapi.migration.role=CANDIDATE
  variables:
    FULL_HOST_URL: "https://migration.example.com"
  artifacts:
    paths: [target/report/migration/**/candidate/**]

migration-compare:
  needs: [migration-baseline, migration-candidate]
  script:
    - mvn -B -o exec:java -pl pw-reports
        -Dexec.mainClass=com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationReportCli
        -Dexec.args="--baseline target/report/migration/$CID/baseline --candidate target/report/migration/$CID/candidate --out target/report/migration/$CID"
  artifacts:
    paths: [target/report/migration/**/migration-report.*]
```

- 产物根目录以业务仓实际配置为准（该仓为 `pw.report.output=target/report`，单数）。
- 比对器**不访问任何 Host**，纯离线；`MigrationReportCli` 读的是目录（含 part 与 sidecar），不是单个 JSON。
- 不经过 MCP：CI 直接 `exec:java` 调 `pw-reports` 内的入口类。

### 11.2 退出码矩阵

| 情形 | COMPARE | ENFORCE |
|---|---|---|
| 全部相等 | 0 | 0 |
| 只有 WARN | 0（`PASS_WITH_WARN`） | 0 |
| 存在 ERROR | 0（`FAIL`） | 非零 |
| `INCONCLUSIVE`（同 Host / 证据不完整 / 正文超限 / 超预算） | 0（`INCONCLUSIVE`） | 非零（禁止假绿） |

### 11.3 并发与隔离

两轮必须独立进程、**同账号串行**（§4.3.1：第 1 轮进程退出、`snapshot.json` 合并完成后才起第 2 轮）；同一流水线并跑多个迁移任务用 `runId` 隔离目录；分片文件按 `pid + threadHash + seq` 命名，互不覆盖；比对阶段可重复执行、可重放历史快照。

---

## 12. 实现落地

### 12.1 包与类

| 模块 | 类 | 职责 |
|---|---|---|
| `pw-core` | `common/config/ConfigRegistry`（新增 16 个键 + `stringValue/intValue/listValue/enumValue` 类型化读取） | 键定义与读值解析的唯一出口 |
| `pw-core` | `common/reporting/ApiCallEvidence` | 证据 DTO（不可变，Jackson 可序列化） |
| `pw-core` | `common/reporting/ReportingBridge#recordApiEvidence` | 新增 default no-op 方法 |
| `pw-api-core` | `api/host/ApiHostResolver` | 统一 Host 解析，修 C-1 |
| `pw-api-core` | `api/migration/ApiEvidenceEmitter` | 在 `reportApiOperation` 旁路组装并投递 |
| `pw-reports` | `report/migration/MigrationEvidenceSink` | 实现桥方法：脱敏 + sidecar + 分片 |
| `pw-reports` | `report/migration/BodySidecarStore` | 正文旁路写读、哈希、预览 |
| `pw-reports` | `report/migration/ApiStableKey` | 稳定键与归一化 |
| `pw-reports` | `report/migration/Canonicalizer` | 排序 / JSON 归一化 / 易变分类 |
| `pw-reports` | `report/migration/MigrationComparator` | 配对、逐字段 diff、verdict |
| `pw-reports` | `report/migration/MigrationHtmlRenderer` | JSON → 模板模型，渲染 `templates/migration-report.ftl` 并拷 `assets/` |
| `pw-reports` | `resources/templates/migration-report.ftl` | 与 `index.ftl` 同源的主题与构件（`.topbar/.kpis/.card/.tbl/.badge`） |
| `pw-reports` | `report/migration/MigrationReportCli` | `main`，离线入口 |

### 12.2 改动点

1. `ConfigRegistry`：新增 16 个键（§5.1），并补齐类型化读取（`stringValue/intValue/listValue/enumValue`），迁移侧不再自建门面。
2. `Entity`：无参构造改走 `ApiHostResolver.currentBaseUri()`；拷贝构造同步收敛。
3. `AbstractRestJob`：`reportApiOperation` 内加开关守卫的旁路投递；关闭时零调用。
4. `ReportingBridge` + `ReportingBridgeImpl`：新增 `recordApiEvidence`；实现侧只转发 sink，开关判断只在 `AbstractRestJob` 一处。
5. `ScrubGate`：新增 `scrub(ApiCallEvidence)` 重载，规则复用；重载导致既有 `scrub(null)` 调用歧义，测试改为显式转型。
6. 时间戳（`generatedAt` / `mergedAt` / 默认 `runId`）一律走 `FrameworkClock`：`pw-reports` / `pw-api-core` 均有形态守卫，直接 `Instant.now()` 会被 `FrameworkSourceShapeTest` 拦下。
7. 无新增第三方依赖：`pw-api-core` 已有 Jackson；`pw-reports` 已有 Jackson + FreeMarker。

### 12.3 不变量

- I1：开关关闭时，生产路径与改造前等价（守卫式 if，不用反射/代理）。
- I2：任何落盘证据都经过 `ScrubGate`，且闸门位于 `pw-reports` 单一实现内。
- I3：`FULL_HOST_URL` 是唯一 Host 覆盖入口。
- I4：报告无覆盖来源字段。
- I5：比较前必排序；同内容不同顺序不产生差异。
- I6：正文不因报告体积而截断；不可比时降 `INCONCLUSIVE`，绝不静默 PASS。
- I7：`pw-api-core` 不依赖 `pw-reports`，`pw-reports` 不依赖 `pw-api-core`。
- I8：迁移能力不依赖 MCP。

---

## 13. 测试方案

| 层级 | 测试类 | 覆盖 | 状态 |
|---|---|---|---|
| 单元 | `ApiStableKeyTest` | 路径参数归一化、大小写、`caseId` 维度、重复斜杠、版本号段不归一 | 已落地（4 例） |
| 单元 | `CanonicalizerTest` | Map 排序、JSON 递归排序、数组有序/无序、`1` vs `1.0`、文本规范化、易变 path 命中 | 已落地（7 例） |
| 单元 | `MigrationComparatorTest` | 全字段差异检出、白名单只 WARN、缺失/新增、同 Host `INCONCLUSIVE`、verdict 优先级、超长正文尾部差异、只有 part 判 `SNAPSHOT_INCOMPLETE`、两侧 runId 各自记账 | 已落地（11 例） |
| 单元 | `BodySidecarStoreTest` | 百万字符往返不丢字节、sha256 内容寻址、预览 UTF-8 边界安全、缺失文件返回 null | 已落地（5 例） |
| 单元 | `MigrationEvidenceSinkTest` | 敏感值不落盘、正文走 sidecar、目录形态、合并与 meta 计数、超限只标记 | 已落地（6 例） |
| 单元 | `ApiHostResolverTest` | `FULL_HOST_URL` 三态、空白串拦截、两条构造路径一致（修 C-1） | 已落地（5 例） |
| 单元 | `MigrationKeysTest` | **`-Dapi.migration.enabled=true` 经 `ConfigReader` 生效**（防 §5.2 回归）、枚举回落、列表切分、数值回落 | 已落地（6 例） |
| 集成 | `MigrationTwoStageIT` | 两轮快照 → 报告 JSON 全链路；断言报告含全部字段类别 | 待补 |
| 契约 | `MigrationReportSchemaTest` | schema 2.0 稳定；断言无 `overrideApplied`/`hostSource`/`candidateHost` | 待补（当前由 `MigrationComparatorTest` 覆盖 schemaVersion 与 Host 值不外泄） |
| 契约 | `MigrationHtmlContractTest` | 走 FreeMarker 模板 + 链接 `assets/report-v2.css`、复制 assets、`.topbar/.kpis/.tbl` 构件在场、两侧 runId 与 verdict 渲染、证据正文 `<script>` 被转义 | 已落地（3 例） |
| 安全 | `MigrationScrubTest` | token/JWT/Cookie 在快照与报告中均为 `*****` 或结构位 | 待补（当前由 `MigrationEvidenceSinkTest` 覆盖磁盘无明文） |
| 门禁 | `MigrationExitCodeTest` | COMPARE/ENFORCE × FAIL/EQUAL/INCONCLUSIVE 退出码矩阵、`--key=value` 形式 | 已落地（6 例） |

覆盖率延续 `pw-api-core` / `pw-reports` 现有 JaCoCo 门槛，新增类纳入统计。

---

## 14. 分阶段准入

| 阶段 | 范围 | 出口 |
|---|---|---|
| P0 设计 | 本文定稿 | 评审通过（v2 已按源码核对） |
| P1 采集与快照 | `ApiHostResolver` + `ApiEvidenceEmitter` + sink + sidecar | 单测通过；开关关闭时现有 464 + 117 测试全绿 |
| P2 比对引擎 | 稳定键、规范化、diff、verdict | 全字段 diff 单测；排序确定性；大正文不丢字节 |
| P3 报告与门禁 | JSON/HTML、`MigrationReportCli`、流水线示例 | 契约测试 + 退出码矩阵 |
| P4 灰度 | 1~2 条业务线 `COMPARE` 跑 2 周 | 无误报（白名单收敛）、无敏感值泄漏 |
| P5 准入 | 关键点切 `ENFORCE` | 变更单审批 |

**回滚**：`api.migration.enabled=false` 即全面回滚（I1）。

---

## 15. 风险与缓解

| 风险 | 影响 | 缓解 |
|---|---|---|
| 正文 512 字符截断（既有路径） | 长响应差异不可见 → 假 PASS | 证据走 sidecar 完整落盘，不复用 `previewBody`（I6） |
| `pw-reports` 反向依赖 `pw-api-core` | 构建环 | 采集走 `pw-core` 的 `ReportingBridge`，闸门留在 `pw-reports`（I2/I7） |
| 用 `ApiFrameworkConfig` 读开关 | `-D` 静默失效 → 空快照假绿 | 统一 `ConfigReader`，并有专门回归单测（§13） |
| 并行下 `occurrenceIndex` 不稳 | 配对错乱 | 键含 `caseId`；或用 `API_ONLY` 多重集比较 |
| 大正文 OOM | 采集进程被杀 | sidecar + 流式比较 + 节点预算，超限降 `INCONCLUSIVE` |
| Cookie 整值掩码 | Cookie 语义差异不可见 | `cookie.compare=STRUCTURE` 只比属性集合 |
| body 内时间戳噪音 | WARN 洪水 | `volatile.json.paths` 内置 `$..timestamp` 等 |
| 同 Host 比对 | 迁移未验证就放行 | `SAME_HOST` → `INCONCLUSIVE`，ENFORCE 非零 |
| 写接口被误重放 | 业务副作用 | 不重放，只跑正常用例 |
| 产物目录继承错键 | 归档脚本抓空 | 只认 `pw.report.output`，死键已删除 |

---

## 16. 验收清单

- [ ] `api.migration.enabled` 默认 false，关闭时零行为变化。
- [ ] 迁移配置全部经 `ConfigReader`，`-D` 与 `ENV` 均可注入且有单测。
- [ ] 只有 `FULL_HOST_URL` 一个 Host 覆盖入口，空白串被拦截。
- [ ] `Entity` 两条构造路径行为一致（C-1 回归单测）。
- [ ] 正文完整落 sidecar，不截断；超限降 `INCONCLUSIVE` 而非静默。
- [ ] 报告覆盖全部字段类别；无覆盖来源字段。
- [ ] 排序后比较，同内容不同顺序判等。
- [ ] Cookie 按结构比较，未放宽 `ScrubGate`。
- [ ] 产物目录只认 `pw.report.output`；`framework.output-directory` 已从代码与 README 移除。
- [ ] `pw-api-core` 与 `pw-reports` 互不依赖；迁移能力不涉及 MCP。
- [ ] COMPARE / ENFORCE 退出码矩阵符合 §11.2。
