---
id: DOC-REPO-0002
title: 变更日志
type: standard
status: active
owner: team-automation
created: 2026-10-22
updated: 2026-12-16
applies_to: repo
tags: [changelog]
supersedes: []
superseded_by: null
---

# 变更日志

> 本文件记录面向**使用者**的变更（新增能力、行为变化、破坏性变更、缺陷修复）。
> 内部重构（仅实现细节变化、无使用方影响）不在此记录——那属于 git 提交历史。
>
> **格式**：遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)；版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。
>
> **维护**：每次合入影响使用方的 PR 时，在 `Unreleased` 段追加一行。发版时把 `Unreleased` 折叠为新版本号并写日期。

## [Unreleased]

### 新增

- 迁移报告整页**改用框架既有报告的设计体系**（共用 `assets/report-v2.css`）：三栏顶栏 + 六格 KPI（Overall / APIs compared / Blocking / Volatile / No drift / Not comparable，各带左侧 4px 色条）+ `Two rounds` 卡 + `Cases` 卡，与 `index` / `feature` 报告视觉一致，不再自成一套卡片样式。
- `Cases` 卡是一张表：Case / Test / Blocking / Volatile / Comparison / Open，表头内嵌两个筛选 `select`（verdict、差异类型）+ `N / M` 计数 + Reset；case 名副行只写 `12 APIs`。表格 `table-layout:fixed` + 定宽列，case 名一行显示不被挤折；case 行各格顶对齐，控制项与 case 名同一视觉行。行内展开才是接口清单，接口再点开才是逐字段对照——同一条接口全页只出现一次。
- 接口在清单里是两行文本块（第一行 方法+路径；第二行 base 与 cand 各占等宽一列、中间 `→`、Δ 右对齐，整列纵向对齐），右侧固定 146px 一列跨两行放 verdict 徽标 + `N diffs`；不再用固定五列表格，700px 侧栏宽度下不叠字换行。
- 明细用 `table.tbl.field-tbl`（`colgroup 180px | 1fr | 1fr`）逐字段左右对照，字段按快照原始顺序；请求头 / 响应头 / JSON 正文一律按 JSON 块左右对看（`.jsonpair` 跨三列、内部 50/50，不设 `max-height` 以免两块各自滚动打架），变更行整行染色；`not captured` 改为 `—`，`identical` / `changed` 等冗余字样移除。执行事实压成一条 `Facts` 三格（标签 + 两侧 url/started）。
- 4xx/5xx 只作为观测值呈现（中性灰胶囊），不再按失败染色——迁移场景里 401 / 500 往往正是用例的期望结果。
- 用例自身状态与两轮比对结论**分成两种形状**：用例状态用方形小签 `.chip-test`（`PASSED` / `FAILED` / `SKIPPED`）独占 `Test` 列，比对结论才是圆角胶囊 `.badge.v-*` 留在 `Comparison` 列，"用例跑挂了"与"接口变了"不再互相冒充。
- 界面上**不再出现比对枚举**：`PASS_WITH_WARN` 这类引擎返回值只在 CSS 类与 `data-verdict` 里，标签统一走 `verdictLabel()` 翻成 `No drift` / `Minor drift` / `Blocking drift` / `Not comparable`；KPI 首格标签 `Verdict → Overall`、`Cases` 表头 `Verdict → Comparison`、筛选项同步改人话（`All results` / `Blocking drift` / …）。
- 只有一轮采到时报告**退化成执行清单**（判据是整轮 `records == 0`）：KPI 四格 `APIs captured / Cases failed / Records / Capture errors`、`Two rounds` 换成 `Capture`（副标题 `single round · nothing to compare`）、`Cases` 表只留 `Case / APIs / Test / Open`、接口行单列只给 `code · elapsed · bytes`、明细两列 `Field | value · <runId>`；`singleSideMarks()` 抹掉全部差异标记，单轮页面不再出现 verdict / diff / 红黄行。
- 迁移快照升级为**运行级 schema 3.0**：每轮除 `snapshot.json`（逐记录新增 `order` / `startedAt` / `finishedAt`）外，另写 `run.json` = `{schemaVersion, run{runId, role, host, startedAt, finishedAt, durationMs, mode, keyMode, records, captureError, snapshotComplete, caseSource}, cases[{caseId, feature, scenario, status, startedAt, finishedAt, durationMs, records}]}`；`migration-report.json` 同步升到 3.0，新增 `runs.{baseline,candidate}` 明细（每个 case 下每个 API 的 `order/url/startedAt/finishedAt/elapsedMs/responseCode/responseBytes/sha256`）。耗时任取 `AbstractRestJob.execute` 请求前后两个时刻，`ApiCallEvidence` 随之携带 `startedAt` / `finishedAt`。
- `ReportBus` 开放 `installed()` / `registerSink(ReportSink)`，新增 `MigrationRunListener`（`api.migration.enabled=true` 且有总线时自动装配）把 feature/scenario/case 真实状态与起止时间喂给迁移报告；没有总线时退化为按证据流聚合，`caseSource=EVIDENCE`（`run.json` 里只有真拿到总线事件才写 `REPORT_BUS`，避免"进程里有总线"被误当成"有场景边界"）。

- 迁移报告的 API 明细改为**按 API 语义分区展示**：请求行（两侧 method + path + 完整 URL）、query / path / form 参数、请求头、请求 payload、响应状态、响应头 / cookies、响应体，每行标 `SAME / CHANGED / MISSING / EXTRA`；payload / 响应体可解析成 JSON 时给字段级差异表，另附两侧原文（折叠）。原先"两侧整条记录 pretty JSON 对贴"取消，`order / sha256 / sidecar` 之类执行元数据不再占版面；全量差异仍在折叠区保留供审计。
- 比对器新增 `baselineRequestBody / candidateRequestBody / baselineResponseBody / candidateResponseBody`：从 sidecar 取正文原文随报告走（单侧上限 16384 字符，超限截断并留 `truncated` 标记），报告不再只有 `preview` 可看。
- 报告里的请求头 / 响应头分区**即使两侧都为空也展示**并写明"no request headers recorded for this call"，避免读者把"没采到"误读成"没变化"。
- 迁移报告的 API 明细改为**逐字段左右对比**：每个语义分区一张卡，卡内 `field / baseline / candidate` 三列栅格，左侧固定基线值、右侧候选值、中间发丝线分隔；字段在分区内按名升序、分区按固定顺序（请求行 → query/path/form → 请求头 → 请求正文 → 响应状态 → 响应头/cookie → 响应正文）。变更行琥珀底、缺失/新增侧红字、相同字段置灰；完整 URL 标 `INFO`（含 host，两轮必然不同）不计差异。正文原文进折叠区双栏 `<pre>`；`.fhead` / `.frow` 栅格子项统一 `min-width:0`，长值换行不再撑破卡片。
- 新增迁移配置 `api.migration.ignore.paths`：逗号分隔的差异路径列表，命中即记 `IGNORE`——进明细与 "all field differences"，但不进 blocking / warning 计数、不影响 verdict，用于"这个字段业务上就不比"（与 `volatile.*` 的"仍然比、只降级"区分）。支持精确、前缀、叶子（不带点）与 `*` 通配；生效值写进 `effective.ignoredPaths`，报告比对表上方渲染 `IGNORED PATHS` 条并注明有多少处差异被排除在裁决外。

### 变更

- 迁移报告 API 明细改为**三列对照表**：`field / baseline / candidate`，标签格灰底（`#eef2f7`）加粗 + 竖线分隔，两侧值格白底；头部下方补一条列头行（`field | baseline · <runId> | candidate · <runId>`），明确左右各属哪一轮。两侧相同的字段仍只写一次值（跨两列），不同则左右各自成格对齐；变更只在候选格上色（浅琥珀底 + 左侧 2px 琥珀条），`MISSING`/`EXTRA` 值格淡红、`IGNORED`/`INFO` 仅降饱和度。卡片外壳与头部（方法徽标 + 路径 + `状态码 · 耗时 → 状态码 · 耗时`）继续复用 per-case 的 `.api-card` / `.api-card-head`。
- 迁移报告里的 **4xx / 5xx 状态码不再染红**：`statusClass()` 把 `>= 400` 归入中性档（与 `<= 0` 同组 `api-s-na`），`.code.c-4` / `.code.c-5` 与 `.api-status.api-s-bad` 统一改成中性灰。4xx/5xx 是迁移对照里的期望观测值，是否算回归由 `code` 字段的 `CHANGED` 行与 verdict 表达，不由颜色表达。补 `MigrationHtmlContractTest#treatsErrorStatusAsObservation` 守住。
- 比对区改为**按 case 分组**：组头写 case 名（`runs.*.cases[].scenario`，缺失时退回 caseId）+ 该 case 的接口数，组内仍是"一行一个接口、点开看逐字段对比"；接口行不再各挂一个 `case <id>` 标签。分组口径从 endpoint 换到 case——迁移要回答的是"哪条用例里哪个接口的哪个字段变了"，按接口平铺会把多条用例的同类调用混在一起。`MigrationHtmlRenderer#apiGroups` 输出 `apiGroups[{caseId, caseName, count, apis[]}]`，补 `MigrationHtmlContractTest#groupsComparisonByCaseName`。同一改动让每轮 run detail 的 case 头在状态未知时不再渲染空白徽标、也不再重复打印与用例名相同的 id。
- 迁移采集侧要求**绑定用例名**：证据的 `caseId` 取自 `ScenarioContext`（Cucumber 由 `FrameworkHooks` 绑 `Scenario.getId()`，JUnit/TestNG 由用例显式 `begin/end`，名字取 `类名#方法名`）。不绑定的话所有调用落进 `caseId="-"`，报告只能按接口平铺并显示 `uncased`；两轮必须用同一个名字，否则 `stableKey` 里带 caseId 的一侧会全变 `MISSING`/`EXTRA`。
- 两侧都没采到的语义分区**整条不渲染**：删掉 "连续空分区合并成一行 `not captured` + 列一串分区名" 的做法。`query parameters, path parameters, form parameters, request headers, request payload` 全空是"这条调用本来就没有这些参数"，不是差异；列出来只会让人以为漏比。`MigrationHtmlContractTest#omitsSectionsWithoutData` 守住。
- **正文里的环境字段不再误判 FAIL**：`Host` 加入内置易变名单（`MigrationComparator` + `ConfigRegistry` 默认值 `api.migration.volatile.fields=date,server,x-request-id,x-trace-id,traceparent,host`）；`diffBody` 除 `volatile.json.paths` 外，正文叶子名命中头部易变名单也降为 `VOLATILE_DIFFERENT`（WARN）。回显类接口（`/api/headers`）会把 `Host` 写进正文，两轮 base 不同时原本必然 FAIL，两条口径同一份名单后 12 个接口全 `PASS_WITH_WARN`、blocking 为 0。补 `MigrationComparatorTest#volatileHeaderNameInsideBodyIsWarningOnly`（45 例）。
- **用例状态与比对结论分开表达**：run detail 的 case 头不再挂与 verdict 同款的胶囊徽标，改成弱化元数据 `test · FAILED`（放在用例名之后，PASSED 绿 / FAILED 红）；比对卡下方另起一行说明"verdict 只表达两轮比对，用例是否通过看 run detail 的 test 状态，两者互不影响"。
- JSON 分区块的标签格改成两行：第一行分区名，第二行 `N` + `diff` 徽标（数字在前、徽标在后，`nowrap` 不折行），数字用琥珀 `#a8480a` 加粗。原来带 "changed" 字样的灰字会跟分区名挤成 "response headers 1 / changed diff" 两截；"changed" 由 `diff` 徽标表达，不再重复写。
- 明细区**去掉重复信息**：删掉 `request line` 分区（`method` + `path` 就是接口行的主键，`url` 只差 host，已在总览 Host 提示里说明），也删掉与接口行同款的卡头（方法徽标 + 路径 + `状态码 耗时 → 状态码 耗时`）。同一条 API 现在只在接口行出现一次方法/路径/状态/耗时，点开直接是字段对照表。补 `MigrationHtmlContractTest#omitsDuplicateCardHead`。
- 明细的灰底降一档：列头 `#e6ebf2 → #eef2f6`、标签格 `#eef2f7 → #f2f5f9`、case 组头 `#f7f9fc → #fafbfd`，悬停 `#eaeff6 → #e9eef6`（竖线颜色不变，仍要可见）。
- 请求头 / 响应头 / **JSON 正文**统一改成**整块 JSON 对象左右对看**：新增 `.api-row.mig-json` 渲染分支与 `MigrationHtmlRenderer#jsonLines`，按节点自身顺序发出"一行一处标点"的 JSON 文本，变更行（`CHANGED`）琥珀底 + 左侧 2px 竖条、`MISSING` / `EXTRA` 淡红、`IGNORED` 降饱和度；分区名与 `N changed` 计数仍写在标签格，正文不再拆成 `accounts[0].username` 那样的扁平行。长行软换行（悬挂缩进），不再需要横向滚动条。补 `MigrationHtmlContractTest#rendersHeadersAsJsonBlocks`。
- 明细各分区行**不再打印 `identical` / `differs` 字样**：未变更就只留分区名（`.mig-sec.is-plain` 压成一行细条、字重降一档），变更才写 `N changed · N ignored` 与 `diff` 标记。两侧相同的值格依旧留空，不重复写同一份值。
- 明细字段**按采集到的原始顺序排列**（不再按名字升序）：`flattenJson` / `flatMap` 走的是快照里的插入顺序，基线先出、候选独有的键追加在后。按名排序会把 `accounts[0].username / password / env / role / profile / displayName` 这类有业务顺序的字段打散，读起来得来回找；分区本身仍按固定顺序（请求行 → query / path / form → 请求头 → 请求正文 → 响应状态 → 响应头 / cookie → 响应正文）。
- 值不一致时**整行/整行 JSON 加底色**：字段表里 `.mig-f.st-CHANGED` 的标签格 `#fbeed4`、两侧值格 `#fff8ec`、候选格 `#fff1d6`；JSON 块里对应那一行 `.jl.c` 琥珀底 + 左侧 2px 竖条；`MISSING` / `EXTRA` 整行（含标签格）淡红。此前只染候选值格，扫读时容易漏掉"这行变了"。

### 修复

- 迁移报告里两侧 JSON 正文不同的 API 被渲染成 `Response body · identical`：`bodySection` 在字段行已经累加过 `changedRows` 之后，又用未赋值的局部变量把它覆盖回 0。改为沿用字段行的计数（diff 分级键同时改为不区分大小写匹配），补 `MigrationHtmlContractTest#marksChangedBodyField` 守住。
- 迁移快照合并把 URL 整段误脱敏成 `http://127.0.0.1:*****`：`ScrubGate` 的 base64 规则字母表含 `/`，`host:port + path` 够 40 字符就被当成 base64 吃掉。改为**模式规则只作用于 URL 之外**的文本，URL 内部仍按 query 名掩码；补回归用例。
- 迁移报告比对表复用 `.api-row` 类名，撞上 `report-v2.css` 里同名 `display:grid` 规则，整表被拉成一列；行类改为 `mig-row` / `mig-det`，并去掉与 Request 重复的 Stable key 列（改为单元格 `title`）。
- 迁移快照合并两处静默丢数据：分片是按线程开的，退出钩子只关"自己线程"那一片（还顺手新建空片），业务线程缓冲的记录全丢（`meta.json` 写 `records=12`、`snapshot.json` 却是 `[]`）；`merge()` 二次调用会把已关分片读成空数组覆盖快照。改为登记所有已开分片、合并前全关，无分片且快照已存在直接返回，合并后新记录重开分片。

- API 迁移信息比对（设计见 `docs/architecture/API迁移信息比对与报告设计方案.md`）：`api.migration.enabled=true` 时，`AbstractRestJob` 在既有结构化日志旁路投递一条 `ApiCallEvidence`，由 `pw-reports` 脱敏后按 `sha256 + sidecar` 落盘为 `snapshot.part-*.json`，进程退出合并成 `snapshot.json`；`MigrationReportCli` 离线比对两轮快照，输出 `migration-report.json` / `.html`（全字段差异、易变字段只 WARN、正文不截断比对）。开关默认关闭，关闭时零开销；`ENFORCE` 模式对 `FAIL` 与 `INCONCLUSIVE`（同 Host、快照缺失、采集异常、正文超限）一律非零退出，避免"两轮都没采到"被当绿。
- 新增 `ApiHostResolver`：`FULL_HOST_URL` 为唯一 Host 覆盖入口，空白串按未设置处理；`new Entity().baseUri` 与 `APIResources.BASE_URI` 收敛到同一解析路径，修掉裸 `Entity` 静默丢覆盖的问题。
- 迁移报告改为**走框架既有模板栈**：`migration-report.html` 由 `templates/migration-report.ftl` 渲染，链接 `assets/report-v2.css`（`StaticAssets` 拷到输出目录），复用总览页的 `.topbar/.kpis/.kpi/.card/.tbl/.badge`，本地打开与 `index.html` 同一观感；页面级样式只补差异级配色与并排正文面板。原先的手写内联 CSS 产物体例取消。
- 迁移报告**按轮记账**：两轮各一个 `runId`（缺省 `<yyyyMMdd-HHmmss>-<pid>`，同秒并发两个 JVM 也不撞目录），报告在 `evidence.runs.{baseline,candidate}` 各写 `{runId, role, records, snapshotComplete}`，顶层不再有单个 `runId`；配对由 CLI 显式给出的两个角色目录决定，不靠 `runId` 相同。
- `pw gen` 新增 `--plan <file>`：需求语义（故事级的 Given/When/Then）由**外部 LLM 或人**写成业务计划 JSON，框架只做确定性的事——故事级校验、按 `--function`/`--version`/`--area` 定命名与落点、按场景收敛。计划里只允许调用已有步骤，工具**只写 feature + glue**，不动 Steps 与页面对象（新步骤是独立代码任务，不伪造方法体）。校验一次报全：短语里出现定位器（`role=`/`testid=`/`css=`/`xpath=`/`#id`/`//`）、出现 `Scenario Outline`、场景缺 `Given` 或 `Then`、标题重复、步骤没有 `delegate`，任一命中即整份拒绝；`--check` / `--prune-stale` 与录制链路同口径。
- pw gen 新增 --brief：只读导出上下文包（本仓已注册 step 句式、该功能已有场景、页面 @RoleElement 字段、计划模板与硬规则），落到用户目录 briefs 下，让 LLM 写计划时读同一份事实，不用每轮自己翻目录。
- `pw gen` 新增 `--inventory`：只读盘点仓里已有的 feature，回答「已有用例没进测试资产怎么办」。扫描范围是 features 根（自动从 `<features>/function` 上退一层，否则旧位置的用例一条都看不见），逐文件判定 `managed`（标准落点）/ `legacy`（旧位置）/ `draft`（录制草稿），给可直接抄的 `pw gen --function <name>` 建议命令，并点出文件自身的问题（`scenario without Then`、`locator in scenario text`）与跨文件重复的场景标题；报告落到 `~/.pw/projects/<repo>-<hash>/inventory/features.md`，不动业务仓。`--brief` 的 `repoFeatures` 用同一份扫描结果，模型写计划时能看到目标功能之外的既有场景。
- `--inventory` 同时盘**四类资产路径**：`feature` / `glue` / `steps` / `pageObject`，另出 `inventory/assets.md`。路径本身就是资产的一部分——同一个类站错目录，生成看不见、索引扫不到，所以按三类 base 判定 `in place` / `legacy location`，列出配置的 base 供核对；一个 assets 都不在 base 内时先报「配置的标准落点与仓里实际布局不一致」，而不是让人逐行读几十条 legacy。跨文件的两类问题也一并报：同一句步骤被注册两次（`DuplicateStepDefinition` 会让套件起不来）、feature 与 steps 对不上（双向点名）。注解匹配前先剥注释（Javadoc 里的用法示例不是已注册步骤），`--brief` 的 `steps` 因此从注释示例里瘦身，并新增 `assetPaths`（四类文件的确切落点）与 `existingAssets`（仓里已有的 glue/steps/page 清单）。
- `pw gen` 每次生成后出**资产影响报告**：按引用关系判定本功能的 feature/glue/steps/pageObject 各是新增、保持还是删除，报告落在 `~/.pw/.../changes/`。
- 新增 `--prune-orphans`：显式要求才删孤儿，删前整份归档到 `changes/previous/`，可随时翻回。

- `pw gen` 新增**页面对象生成**（Role-First 搬运）：录制里的 `role=` / `testid=` 抬成 `@RoleElement` 字段，同名去重、已有字段（含人补的 visible/key）不动；`css=` / `xpath=` / 纯 `id=` 不生成字段，只留 `// TODO locator gap` 并进缺口清单（用户目录 locators 下按功能与版本命名）；缺口用 `--locators` JSON 回灌，只收 role/testid

- `pw gen` 支持 `--augment`：目标已存在且是**手写**文件时不再新建、也不整份覆盖，只追加缺口——Glue 按**句式**去重（已注册的句式一条都不再生成，重复注册会在 Cucumber 注册阶段抛 `DuplicateStepDefinition`，整个套件起不来），Steps 按**方法签名**去重，feature 按**场景比对**（见下一条）；已有方法体一个字不改。生成前会扫一遍本仓源码根（`pw.artifacts.java.root`）的 `@Given/@When/@Then` 句式，命中即视为"本仓已实现"，只出场景行、不出 Glue。**增量现在是默认口径**：目标已存在（谁写的都算）就合并，不需要开关；`--augment` / `--accept-changes` 保留为兼容别名（旧脚本不会因为语义升级而突然失败）。要整份推倒重来用 `--replace`。
- `pw gen` 能识别**行为变更与功能变化**：feature 按场景比对，区分新增（追加）、步骤变了（**默认就地按新需求改写**，旧块归档到 `~/.pw/.../changes/previous/`、报告逐行列 `- removed:` / `+ added:`；`--check` 只看不写，落后即退出码 3）、步骤相同但标题不同（不追加第二份、也不标失效）、前提与期望相同只有操作不同（追加并提示）、仓里已失效的场景（打 `@stale`，`--prune-stale` 才删；重新被需求描述时自动摘标签）。报告落在 `~/.pw/projects/<repo>-<hash>/changes/`，不进业务仓。
- `pw gen` 支持 `--area <name>` 按**功能分区**组织生成物：产物收进一层目录（`tests\logon\username_validation\...`、`features\logon\...`），类名加分区前缀（`LogonUsernameValidationGlue/Steps/Page`）。分区取 `pre-logon` / `logon` / `homepage` 或任一功能名，写成 `pre-logon` 会规范成 `pre_logon`（连字符进不了包名）；功能名已带分区前缀时不叠加；分区与功能同名、分区不是合法包段都在推导阶段拒绝；不给 `--area` 时落点与之前完全一致，老仓无需迁移。

- `pw gen` 支持把录制出来的**控件动作**抬升成本仓**已有的业务步骤**：`--steps-map <file>`（或 `-Dpw.codegen.steps.map`）指向业务仓自己的 `requirements\steps-map.json`，规则形如「NAVIGATE(url) + FILL + FILL + CLICK → `logon DBB {string} environment as user {string}`」，按**最长序列优先**匹配，未命中的动作仍回落为录制级步骤并留在产物里作为缺口清单。抬升后的句子若声明了 `definedBy`（本仓已有实现），生成器**不再生成该句的 Glue 与 Steps 方法**——重复注册会让 Cucumber 在注册阶段抛 `DuplicateStepDefinition`，整个套件起不来。词表错误一律在**加载期**失败：占位符与实参不齐、动作名拼错、正则编译不过、把 URL 约束写在非 `NAVIGATE` 动作上；实参取不到时**不抬升**而不是生成空参句子。不给 `--steps-map` 时行为与之前完全一致（录制级生成）。

- 工具与框架能力的**用法**改为随包分发的 Skill，不再只写在 HTML 与代码注释里：`mcp-tool-usage`（17 个工具的分工、快照翻页口径、终态标记、审批、刻意不暴露的能力、网页自述工具）、`route-dsl`（匹配口径、四种能力、`register()` 与 `done().start()`、清理与采集）、`api-capture`（按 `BrowserContext` 隔离、只返回已物化记录、序号隔离、失败报告出口）、`requirement-to-bdd`（口语需求 → Given/When/Then：场景里不许出现定位器与 URL、录制稿只当草稿、**本仓自带的仓库级 Skill 先读、以源码为准、生成物不许手改**、先搜后写复用现有 feature 与 step 词汇、一个场景一个 `When`、**不写 `Scenario Outline`**——多行会被折成一个 outcome，`rerunFailingCounts` 数的是场景而非数据行，所以一行数据一条独立 Scenario，同一步要吃一张表才用 `DataTable`、环境造不出的状态用 mock 造、`needs_clarification` 标记、交付前自检）。`pw mcp setup` 自动落到 `<状态根>\skills\<name>\SKILL.md`；新增 `pw skill list|show|install`（`--dir` 指定客户端技能目录，已存在且内容不同需 `--force`）。`pw mcp doctor` 增加 `Skills` 检查：四份是否在包里、frontmatter `name` 是否与目录一致、`description` 是否为空，并用客户端真实 `tools/list` 逐个核对 `mcp-tool-usage` 是否覆盖每个工具——新增工具不更新说明书会直接报 ERROR；状态根副本与包内不一致报 WARN 提示重跑 `mcp setup`。

- `pw mcp doctor` 增加固定检查 `Tool exposure`：按客户端**实际拿到的** `tools/list` 断言暴露面，而不是再抄一遍常量——人工执行链（`approve`/`gen`/`run`/`flow`/`cases`/`init`/`setup`/`doctor`/`version`）与源码面（`impact`）不得出现；参数名不得含 `path`/`file`/`dir`/`folder`/`sources`/`features`；页面自述工具只能走 `list_webmcp_tools`/`call_webmcp_tool` 两个固定身份；未分类的新工具报 WARN。摘要行给出「只读 / 写 / 不可信」三组计数与策略来源，明细行给单条原因。内置基线随 jar 生效，可用状态目录的 `exposure.json`（或 `-Dpw.mcp.exposure.file` / `PW_MCP_EXPOSURE_FILE`）加严或扩展：`extraTools` 放行已评审的新工具、`denyTools` 追加禁止、`denyParams` 追加入参禁用词、`expectTools` 要求必须存在（被误删立即报错）；未知键、非 `lower_snake_case` 名字、更高 `schema` 一律失败而不静默忽略，`impact` 与人工执行链不可被覆盖。
- MCP 审计事件以 `metadata.callid` 配对 intent/result，只有 `result` 阶段计入执行/失败/审批消耗；悬空 intent 单列为 `unknownOutcome` / `auditGaps`，迟到完成沿用同一 `callId`，不再误报缺口；超时事件标记为 `auditphase=interrupt`，只保留 `timedOut` 指标，不与迟到 result 双计。`pw doctor` 启动时读取最近审计文件并暴露意图/结果配对缺口（WARN，不阻塞 `pw run`）。
- MCP stdio 桥的 stderr 统一为 `[mcp][info]` / `[mcp][warn]` / `[mcp][error]` 三级；不提供 `logging/setLevel`，也不发 `notifications/message`。progressToken 仍只有开始/结束两帧（0/1，无中间百分比），健康检查走 `pw doctor` + stdio `ping`，不提供 HTTP endpoint。旧部署若仍使用审计文件同目录的链密钥，必须显式设置 `-Dpw.mcp.governance.auditChainKeyFile=<旧路径>`；新部署默认落 `~/.pw/audit.chain.key`。
- MCP 业务仓配置新增非秘密别名与域名遮蔽字段：`.pw-mcp/config.json` 在 `schemaVersion=1` 下支持 `aliases.envProfiles`、`aliases.usersByEnv` 与 `redaction.internalHostSuffixes`，只承载别名/后缀，不承载真实账号、URL、口令或 key；旧配置缺字段按空值兼容，`pw mcp init` 写出空值，`pw-mcp:setup` 的 parse→write 保留业务仓已填值。MCP 出参对白名单外的 `username/user/account/profile/env` 类字段统一 `<redacted>`，并按配置后缀遮蔽内部域名 host（保留 path/端口、按点边界匹配）；未配置时保持旧行为，`pw mcp doctor` 分别给出 WARN。框架代码不内置具体内部域名。
- MCP 审计增加 HMAC-SHA256 哈希链与治理配置快照：每条 JSONL 记录写 `seq` / `prevHash` / `chainHash` / `keyId`，读侧校验删行、改行与重排；链密钥默认落 `~/.pw/audit.chain.key`（可用 `-Dpw.mcp.governance.auditChainKeyFile` 指向受控位置），不再与审计文件同目录。写入按「JVM 内路径锁 + `.lock` 文件锁」串行，锁内刷新链尾再追加；轮转跨代续链，升级前的无链历史按 legacy 前缀处理，链开始后混入无链行才报脏。审计链另增独立外部锚点：`-Dpw.mcp.governance.auditChainAnchorDir` / `PW_MCP_GOVERNANCE_AUDIT_CHAIN_ANCHOR_DIR`（默认 `~/.pw/audit-chain-anchors`），每份审计文件按 ID 单调记录已达到的最大 `seq` / `hash` / `keyId`，与审计追加在同一把锁内推进；读侧把锚点无效、同序号 hash/keyId 不一致、审计链短于锚点都计入 `chainFailures`，允许审计链领先锚点以容忍「写完审计、更新锚点前崩溃」。`pw doctor` 增加「审计链密钥」与「审计链锚点」检查，锚点落在审计目录内会 WARN，生产应指向独立受控/只读存储（若审计、密钥与锚点全部可写，仍可合谋回滚）；启动配置快照覆盖 `browserWrite`、principal、审批/审计文件、预算、签名密钥有无与 WebMCP 工具面，配置未变不重复留痕。
- MCP 审批与 WebMCP 身份绑定收紧：pending 携带服务端 principal，`pw approve --pending` 缺省签核人取该 principal（桥侧拒绝 `signer != principal` 的 grant），`--list` 展示绑定主体，手工签核显式警告可能不被桥接受。WebMCP 审批指纹绑定 `frame + 工具名 + 未截断 frameUrl 摘要`，页面自述的 description/schema/hints 不参与治理；长 URL 尾部差异、显式 frame 切换都会让旧授权失效，调用前重新列举发现实现变化时驱逐名单并拒绝执行。
- 审计汇总口径新增 `events.chainFailures` 与 `events.controlEvents`：`RESET` / `CANCELLED` / `POLICY_CHANGE` 统一按控制面事件处理，不再把复位/取消算成工具 `notExecuted`；`AuditReportCli` 对篡改、删行、缺密钥等链损坏返回退出码 3（原「畸形行」口径保留）。已放行调用的审计写失败 fail-closed，未放行调用的审计写失败只告警——原「所有审计写失败都不翻转结论」的文案已修正。
- MCP 桥的对外文案（`tools/list` 的 13 条工具描述 + 18 条参数描述）改由 NLS 资源 `mcp/mcp.nls.json` 提供，内置 `zh-CN` / `en-US` / `zh-HK` 三语言；语言按 `-Dpw.mcp.nls.locale` → 系统 Locale（精确、再同语言）→ 文件首个语言键解析；文件按 `-Dpw.mcp.nls.file`（单文件）→ `-Dpw.mcp.nls.dir` + `-Dpw.mcp.nls.name`（目录 + 文件名，业务仓文件名不固定，故不设默认名，缺名时报错并列出该目录可选的 `*.json`）→ 只给名字时在 `<工程根>/src/test/resources/nls`、`<工程根>/requirements/nls` 下找 → classpath 默认解析。`maxElements` 上限与默认值以 `{max}` / `{default}` 占位符注入，仍只从常量来。启动即校验：缺键、残留占位符、顶层非语言键（如 `log`）、仅大小写不同的重复键都直接启动失败并在 stderr 写明"缺哪些键 / 有哪些语言 / 改哪个文件"。错误消息与 stderr 运维日志不进 NLS（它们是脚本与客户端匹配的契约）。`locate_element` 的描述写明：返回的 `name`/`text` 只用于定位与回显，写断言要 `NLSUtils.containsText/matchesText`（全角半角与中英标点由它归一），期望值取业务 NLS，不要 `assertEquals` 原始串。`zh-CN` 文案与迁移前逐字一致，默认语言下行为不变。
- `pw gen` 支持接口案例表 → 用例：`requirements/<功能>/api/*.md` 里的**一行 = 一条独立 Scenario**（不合成 Scenario Outline），生成的 feature **只有 UI 行为**（正文动作 + 该行字段取值）、**没有 api 校验步骤**——接口的 monitor / 断言 / mock / modify / delay 仍在运行时动态编排；表格里的期望（status / code）落在生成的 Steps 类 `API_EXPECTATIONS` 清单里，生成物不引入路由 DSL 依赖。生成台账新增 `apiCaseFiles` / `apiCases` / `warnings`（提醒不阻断生成）。
- `docs/README.md` 文档总索引：按「意图 / 模块 / 架构 / 设计 / 历史评审」分区登记，**只登记已存在且链接可达的文件**。
- 6 个框架模块补齐 README：`pw-core`、`pw-web-ui`、`pw-api-core`、`pw-route`、`pw-codegen`、`pw-reports`；`pw-cli` 随新模块提供 README。
- MCP 桥新增页面 WebMCP 接入：固定工具 `list_webmcp_tools` / `call_webmcp_tool`（页面工具不注册进 `tools/list`，调用只认最近一次列举结果，走同一治理边界）；默认关闭，需显式 `-Dpw.agent.webmcp.enabled=true` 才给浏览器追加 `--enable-features=WebMCP`。
- 新增审计汇总离线 CLI `AuditReportCli`（`--file` / `--json` / `--top`）：读取治理 JSONL，汇总决策、风险、来源、工具计数与失败原因 TOP N、审批签发与消费数；退出码 `0` 正常 / `1` 用法错误 / `2` 输入不可读 / `3` 存在畸形行。
- 新增编排层模块 `pw-cli` 与单入口 `pw.cmd`（`pw <command>`）：统一退出码 `0` 通过 / `1` 用法 / `2` 输入不可读或目标冲突 / `3` 校验或执行失败 / `4` 环境不就绪；只做装配，不重写既有能力，零新增第三方运行时依赖。
- 新增 `pw doctor`：预检 JDK、`pw-cli/target/lib`、浏览器渠道、MCP 白名单、宿主类、治理与审计路径、WebMCP、IDE 桥脚本；阻塞项（缺依赖 / 显式配置不可用）退出 4，提醒项不阻塞；不建目录、不启动浏览器。
- 新增 `pw setup`：生成根目录 `mcp-server.cmd` 并打印 IDE `mcpServers` 片段（不改写任何 IDE 配置）；写入脚本的值走白名单校验而非转义，目标已存在且内容不同需 `--force`。
- 新增 `pw gen` / `pw run` / `pw audit` / `pw flow`：需求生成、Maven 执行、审计汇总与三段串联；产物按 `target/pw-run/<runId>/` 分目录留存，`run.json` 台账区分 `ok` / `failed` / `skipped` 并写明原因。
- 新增 `pw init`：生成最小可跑用例工程骨架（缺省 `test-automation/`）——`pom.xml`、一个不访问外部站点的 feature，以及 Runner / Glue / Steps / Page 四层各一个文件。依赖<b>坐标与版本</b>都从框架根 `pom.xml` 读（Maven 坐标是 `com.hsbc.cmb.dbb.hk.automation`，与 Java 包名的 `…hk.dbb…` 段序不同，写反的后果是依赖解析去远端找一个不存在的坐标）；目标文件已存在且内容不同需 `--force`；拒绝在框架根目录生成。
- 新增 `pw check`：把「本该 CI 帮你看」的三件事收成一条本地命令——`mvn -B verify`、各模块 jacoco 覆盖率汇总、`docs` 与根 README 的相对链接；结果写 `target/pw-check/<runId>/check.json`，任一失败退出 3。构建失败时覆盖率记 `skipped` 并写明「读到的是上一轮报告」，不报 0% 通过；没有报告时覆盖率显示 `-` 而不是 0%。
- 根 `pom.xml` 的 jacoco 增加 `report` 执行（`verify` 阶段）：此前只采 `jacoco.exec` 却从不汇总，覆盖率数字等于不存在。**只报不拦**——没有合入环节时，阈值设了也守不住。
- 新增 POSIX 启动器 `./pw`：与 `pw.cmd` 同一套子命令与退出码（`:` 分隔 classpath、`exec` 让信号直达 java、未构建时退出 4）。`.gitattributes` 钉 `pw` 与 `*.sh` 为 LF，`*.cmd` / `*.bat` 为 CRLF。
- `pw setup` 新增 `--shell <cmd|sh>`：缺省跟随当前操作系统；`.sh` 用 LF、POSIX classpath 分隔符与 `exec java`，`.cmd` 仍用 CRLF。`pw doctor` 改为读取本平台的桥脚本（`.cmd` / `.sh` 各自优先），不再只看 `mcp-server.cmd`。
- `pw gen` 新增**按功能生成**（`--function <功能> [--version vN] [--module <用例工程>]`）：产物落**用例工程源码树**而不是 `target/pw-run/<runId>/gen`——落在 target 的脚本不在任何编译路径上，`pw run` 看不到它，"生成完就能跑"这条闭环此前是断的。落点由工程内 `pw.conf` 决定（`pw.requirements.root` / `pw.artifacts.java.root` / `pw.artifacts.{feature,glue,steps,pages}.base`），具体路径 = base + 功能 + 角色；**包名由目录推导**，保证「目录与包名同构」，推不出就拒绝生成而不是产出编译不过的文件。不给 `--function` 时行为不变（草稿落 target）。`pw init` 生成的骨架同步改成同一套布局，并附带 `pw.conf` 与需求树说明。
- 需求按**功能 + 版本**组织：`<requirements.root>/<功能>/<版本>/requirement.md`（每版完整自包含，生成结果与读取顺序无关），接口需求放在同一功能下的 `api/`（字段值 → 期望结果用表格写，一行一个案例，**对应一条独立 Scenario，不合成 Scenario Outline**）。版本既进 feature 文件名（`login.v2.feature`）也进标签（`@login @v2`），`pw run --tags "@login and @v2"` 可只跑那一版。
- `snapshot` 新增 `refFormat`（缺省 `role-name`，可选 `index`）：`index` 下元素 `ref` 变成 `e0..eN` 短索引，`perform_action` 的 `target` 两种形态都收；任何动作之后快照失效，需重新取 `ref`。500 元素实测单页载荷 130.6 → 79.6 B/元素（约 −39%，名称越长省得越多）。
- 新增业务页面文案目录（`PageNls`）与 `nls` 工具：把**页面元素 ↔ NLS key** 交给模型，而不是让它猜。表从业务仓读——`-Dpw.mcp.pageNls.dir=<目录;目录>`（递归 3 层）或默认 `<工程根>/requirements/nls`（存在且有 json 就用它，否则退 `src/test/resources/nls`），`-Dpw.mcp.pageNls.filter=logon,footer` 可按当前功能裁剪文件，`-Dpw.mcp.pageNls.locale` 定页面语言（缺省跟随桥文案语言）。`nls` 三个 op：`lookup` 按 key 回各语言文案与来源文件、`search` 按可见文本找候选 key（精确在前）、`list` 看文件构成/键数/被跳过的非语言表/同键冲突。**宽松加载**：`log` 这类顶层数据表跳过并记账、仅大小写不同的 key 按不同 key 保留（业务仓 `NLS_idv_logon.json`、`reset.json` 就是这种形状），只有"同 key 同语言不同值"记冲突且先到先得。取值为匹配准备**可见形态**：块级标签换空格、行内标签删除、解 `&nbsp;`/`&copy;` 等实体、去 `{{var}}`、NFKC 全角归半角、折叠空白，因此页面上渲成"保安編碼(6位)"也能对上 NLS 里的 `<strong>保安編碼</strong>（６位）`。业务表缺文件或为空**不阻塞启动**：`nls` 回 `available=false` 并说明该配哪个属性，stderr 多打一行 `[mcp] pageNls=<lang> files=N keys=N first=<file>`。实测业务仓现有三份表：355 键 / 3 语言 / `reset.json` 与 `NLS_idv_logon.json` 的 `log` 表均被正确跳过。
- `snapshot` 新增 `nlsKeys`（缺省 `false`）：开启后每个元素多一个 `nls` 字段，**只在文本唯一命中业务表时**标注——`Cancel` / `Continue` 这类被多个功能各自定义的文案一律不标，避免生成脚本断言到别的功能文案；翻页中途改这个开关会被拒绝（要求回 `offset=0` 重采），否则同一快照两页的"有没有 key"口径不一致。
- `pw setup` 默认把 `pageNls.dir` 写进桥脚本：`-Dpw.mcp.pageNls.dir=<工程根>/requirements/nls;<工程根>/src/test/resources/nls`（前者优先，后者兜底既有资产），`--page-nls-locale zh-HK` 可一并写死页面语言，`--no-page-nls` 回到"只认手工 `-D`"。目录**此刻不存在也照写**——脚本是给以后用的，不该为"新目录还没建"再跑一次 setup；`--page-nls-dir` 与其它写进命令行的值同档白名单校验。
- `pw doctor` 新增「页面文案」一项：报页面语言 / 生效文件名 / 键数 / 目录 / 全部可用语言，走与运行时**同一套**解析（`PageNls.inspect`，只读不改进程状态）。指了目录但不存在、JSON 读不了、同键不同值都按 WARN 报（业务表是数据源，永不阻塞），输出形如 `zh-HK · 3 文件 · 355 键（mcp-server.cmd）`。
- MCP `perform_action` 动作面补齐到执行层全部 10 个原语（新增 NAVIGATE / WAIT / ASSERT_TEXT / SWITCH_TO_POPUP）。action 枚举直接取自 `Command.ActionType`；NAVIGATE 与 `open_page` 共用靶场 fail-closed 校验；ASSERT_TEXT 支持 NLS key 与结构化 expected/actual；动作结果默认回带稳定后的快照与 `delta`（appeared / disappeared / changed refs），`settleMs=0` 仅在显式传入时关闭静默窗口。
- MCP 新增 `page_diagnostics`：一次返回 URL / 标题、可视区 PNG（独立 image content block）、console error 与失败请求摘要；默认 `fullPage=false`，列表与截图均有硬上限并声明 `truncated`，文本统一走审计脱敏。该工具只读，但按 `snapshot` 同级（MEDIUM）治理，不再因风险目录缺项被默认 CRITICAL 拒绝。
- MCP 支持标准 `notifications/progress`（`tools/call.params._meta.progressToken`）与 `notifications/cancelled`：取消只关闭当前页会话、不置毒浏览器，下一次 `open_page` 重建；`pw/inflight/reset` 仍是会禁用浏览器工具的重量级逃生舱。`initialize` 同时声明 `logging` / `progress` 能力。
- 定位新增 CSS / XPath 与显式 `nth`：PLACEHOLDER 保持独立策略，选择器值里的分号不再被误当属性分隔符；结构定位的 `nth` 明确选中第 N 个重复元素，XPath 不穿透 shadow DOM / iframe。

### 修复

- 迁移快照合并修掉两处**静默丢数据**：① 分片是 per-thread 的，退出钩子跑在自己的线程上，只看当前线程的分片——本轮 12 条记录、`meta.json` 写着 `records=12 / snapshotComplete=true`，`snapshot.json` 却是空数组；合并前改为关闭**所有**打开的分片。② `merge()` 重复调用会把已合并的分片列表读成空、再用空数组覆盖 `snapshot.json`，现在无分片且快照已存在时直接返回既有快照。合并后新记录会重开分片，不再写进已删除的文件。
- `--prune-orphans` 改为**三方对账**：请求删除 / 实际删除 / 跳过（句式重复不唯一、找不到字段声明、文件已不在盘上）。有跳过项时报告逐条列原因，本次生成以退出码 3 失败——不再出现「报告说没事、代码一行没动」。
- 删除只摘掉目标方法与字段所占的行，其余行原样保留：CRLF 文件删完仍是 CRLF，一次删除的 diff 就是被删块本身，不再把整个文件的行尾统一成 LF。
- 影响报告与归档目录按**分区**命名：`--area logon --function login` 出 `logon.login.v1.impact.md`（归档同名），两个分区的同名功能不再互相覆盖。
- `perform_action` 动作后回带的快照改用**上一次快照的 `refFormat` 与 `nlsKeys`**，并写回快照缓存：此前固定按 `role-name` 采，要 `index` 的客户端拿到的是它认不了的 `eN`，紧接着的动作还会被提示"改用 refFormat=index"（它本来就是那么要的），回执里的 `snapshotId` 也不可翻页。默认（未要过 `index`）仍是 `role-name`，老调用不受影响。
- `call_api` 的字段脱敏不再**静默删键**：值替换为 `[redacted]` 并多回一份 `redactedFields`（最多 50 条路径）。此前 `tokenCount` 这类名字命中即整块消失，调用方会以为接口没有该字段。业务 provider 抛异常时补一条 WARN（异常类型 + 已脱敏消息）与 DEBUG 栈，回执仍不给细节但说明去看服务端日志。
- `nls` 的 `assertWith` 与"查不到 key"提示改由 `mcp/mcp.nls.json` 提供（`mcp.nls.assertWith` / `mcp.nls.searchNoMatch`，zh-CN、en-US、zh-Hant 三份齐全），不再硬编码在 Java 里。
- `pw mcp doctor` 不再为了"检查目录"而 `mkdirs()`：缺目录报 WARN（首次写入时自然创建），只读现场（镜像、审计快照）也能跑完诊断。
- `McpChecksums.sha256` 改为 64 KiB 流式摘要：`serve` 启动要哈希整条 classpath，`readAllBytes` 在几十兆 jar 上白占一份堆，超大文件直接 OOM。校验口径与逐文件核对逻辑不变。
- 审批文件写入补上持久化屏障：临时文件先 `force(true)` 再 `ATOMIC_MOVE`，替换后对父目录再 fsync 一次（平台不支持就跳过）。此前只做原子改名，掉电后可能出现"改名已落盘、内容未落盘"，`approvals.json` 会静默回退成旧版本甚至空文件——授权属于控制面数据，不能靠运气。
- 审计写入不再**每个事件建两次目录**：审计目录进程内只建一次，目录被外部删掉时由重开路径补建一次。这条路径在每次工具调用的同步段上，实测把单事件固定开销从 5.42 ms 降到 4.75 ms（intent 事件，含 HMAC 与链校验）。result 事件的 36 ms 级耗时主要来自 `force(false)` 把脏页刷到盘，属于持久化强度而非框架开销，未改动。
- `pw mcp setup --force` 重置配置前会先留一份可回滚副本（`config.json.bak`，再重置依次 `config.json.1.bak`），并把"哪些字段被重置回模板"逐项打印出来。此前重置是静默的：`governance.principal` 从运维设的 ID 变回 `REPLACE_WITH_YOUR_ID`，输出里只有一句 `MCP config ready`。重置时还会保留运维主体——签核身份不是模板默认值，不该被顺手改掉。
- 出站目标校验补上**数值化主机的写法**：`0x7f000001`、`2130706433`、`0177.0.0.1` 这类按 WHATWG 都会落到 `127.0.0.1`，但形状不是点分十进制，此前直接当域名放过；现在凡是 IPv4 形状但非规范点分四段的写法一律拒绝，主机名同时做大小写与根点归一（`127.0.0.1.`、`LOCALHOST` 不再绕开回环判定）。通配 DNS（如 `127.0.0.1.nip.io`）仍需解析后才能判定，属另一类问题，本次未动。

### 变更

- 变更（配置面清理，第三批 · 键定义收敛）：`pw-api-core` 的 `api.domain.enums.ConfigKeys` 已删除，按职责拆成两处——`http.connection.timeout` / `http.socket.timeout` 两个**真键**改为经 `ApiFrameworkConfig`（即 `ConfigRegistry`）读取，其余节点名迁到 `api/config/ApiConfigPaths`。原因：该枚举把「可覆盖配置键」与「HOCON 结构节点」（`end-points`、`headers`、`query-params` 等）混装在一起，导致超时键在枚举和注册表各存一份字面量——注册表改名或改默认值时枚举侧不报错，只能在运行时暴露。新增 `ApiConfigPathsTest` 守卫：节点值必须是合法小写 HOCON 路径、且不得等于任何已注册键，`api.base.uri` 必须仍是 `api.base.uri.default` 的父节点。行为无变化。业务仓 `config-keys-golden.txt` 已同步删除前两批移除的 7 个键（否则 `ConfigKeysGoldenTest` 双向断言会红）。

- 变更（配置面清理，第二批）：移除 `http.connection.pool.max-total` / `max-per-route` 两个**从未生效**的键与配套访问器，以及 `picker.wait.timeout.ms`（拾取器实现已不存在，键无任何读取方）。连接池调优在当前 rest-assured 版本组合下与 Groovy 客户端强转互斥（`InternalHttpClient` 强转 `AbstractHttpClient`，实测整批用例失败），该决策此前只写在代码注释里、键却留着，运维照配置调参不会生效；现在配置面与实现能力对齐，`pw-api-core/README.md` 也补了说明。另把 `pw.report.render.timeout.seconds` 的读取从字面量改为 `ConfigRegistry.REPORT_RENDER_TIMEOUT_SECONDS`，消除同一键的双份定义（该键一直生效，行为不变）。

- 变更（配置面清理）：删除三个全仓零消费的死配置键及其访问器——`framework.output-directory`（`ApiFrameworkConfig.getReportOutputDirectory()` 从无调用方，报告目录早已由 `pw.report.output` 单一决定）、`logging.console.pattern` / `logging.file.enabled` / `logging.file.pattern`（根日志级别由 `LoggingLevelConfig` 直接读 `ConfigRegistry` 生效，这三项无人读取），同时移除重复的 `getLogLevel()`、无人调用的 `getSocketTimeoutDefault()`、`getErrorMessage()` / `getEndpointNullErrorMessage()`。行为无变化：日志格式仍由 `pw-core/src/main/resources/logback.xml` 决定，报告目录仍是 `pw.report.output`。若某仓配置过这些键，它们从来就没生效过，删除后仍是无效配置（不会报错）。

- 变更（客户端定义落位）：客户端的 stdio 定义不再写进业务仓 `.vscode/mcp.json`，改为状态目录 `~/.pw/projects/<repo>-<hash>/mcp.json`，由 `pw mcp setup` / `pw mcp init --ide none` / `pw mcp browser on` / `pw mcp print` 统一生成；`pw mcp doctor` 的检查项从「IDE config」改为「Client config」，对比的是同一路径。仓库里除 `tools/pw.cmd` 外不留任何配置或客户端文件，使用者只需把这一份定义导入客户端一次。`McpConfig.IDE_CONFIG_RELATIVE` 随之删除，`3-install.ps1` 去掉 `-Ide` 开关并把定义复制到剪贴板，`4-doctor.ps1` 同样打印并复制（`-Format shim|java|both`）。

- 变更（MCP 输出契约）：stdout 帧改为整帧序列化/整帧入队，单帧上限 8MB，队列与预算按字节计价，超限时回 `-32603` 并区分「字节预算不足」与「队列满」；进度通知被预算拒绝时计数后丢弃，但 `notifications/tools/list_changed` 等控制通知走独立 64KB 预留配额，预留也耗尽时放回队首等待下一轮，不再违背能力声明。结果帧最终被输出拒绝时，审计另写一条 `OUTPUT_REJECTED` 控制面证据（按 `rpcid` 与工具结果配对），`pw audit` 单列「交付」指标；工具执行的 `succeeded` 语义不变。
- 变更（MCP 诊断语言）：MCP 运行时、审计 CLI、`setup` / `approve` / CLI 顶层与 Maven 插件的诊断输出改为英文，便于日志采集与脚本匹配；`--help`、审计报告正文等面向人的材料继续沿用中文，不属于日志语言切换范围。
- 变更（分发验签运维）：稳定入口启动前验证清单签名，公钥默认读取 `~/.pw/mcp-trust/pw-mcp-dist-public.key`，可用 `-Dpw.mcp.dist.publicKeyFile` / `PW_MCP_DIST_PUBLIC_KEY_FILE` 指向只读挂载；换机或 CI 首次启动必须先由发布渠道投放公钥，缺失时 fail-closed，安装说明已补充这一步。
- 变更（MCP 二次复核）：审批存储 IO/锁故障改为显式 `approvalStorageUnavailable`，不再写成授权失效且授权保持可重试；审计报告的 `risks/sources/principals` 与决策/tools 统一按每次结算调用计数，控制面只进决策/主体；stdout 异步队列改按 16MB 字节预算约束，超限时该次调用回 `-32603` 并计入 `stdoutRejected`，预留 64KB 保证错误回执可写出；稳定入口启动前补验清单签名；审计文件名收敛到治理配置常量；两个 doctor 共用回环开关合并口径，诊断行不再出现双前缀。
- 变更（MCP 审计与协议口径）：`pw audit` 的「决策」只统计已结算结果与控制面事件，intent / interrupt 不再让 `ALLOW` 翻倍；校验拒绝审计改为按时间窗限流并汇总被抑制数量，拒绝事件携带参数摘要；schema 标量改为严格十进制 + `BigDecimal`，非法 JSON-RPC id 回 `-32600`；审批补偿写失败计入 `rejectedWrites` 并 fail-closed，审批文件 no-op mutation 不再全量序列化；导航/切页后的最终 URL 二次校验，命中即返回 `blocked` 并收口会话；测试用回环开关启动时告警、进入治理配置快照，`pw doctor` / `pw mcp doctor` 均可提示生产禁用，审计链密钥迁移提示接入 `pw mcp doctor`。
- 变更（MCP 审计可信度）：一次性授权重放导致的 `consume` 失败现在补写同 `callId` 的 DENY result，不再留下无结论 intent；`pw/inflight/reset` 审计按真实状态记录 `browserPoisoned`，纯文本调用复位不再虚报浏览器置毒；工具名/参数/进度 token/能力缺失等校验拒绝也按类别限量留痕，不再只有策略拒绝可追溯；检测到旧版同目录审计链密钥时，`pw audit` / `pw doctor` 直接提示 `-Dpw.mcp.governance.auditChainKeyFile=<旧路径>`，不把「密钥换位置」误报成「链被篡改」。
- 变更（MCP 协议与审计口径）：数值/整数/布尔标量统一接受 JSON 原生值与可解析字符串，按 double 校验有限性与 schema 边界，移除整数 9 位魔数；`failureReasons` 只统计 ALLOW 后执行失败，DENY/TIMEOUT 原因单列 `denyReasons`；审计报表不再把拒绝次数混进失败率；同步写入失败改计 `rejectedWrites`、异步写失败才计 `lostEvents`，治理门禁读两者之和；未声明的 resources/prompts 能力统一回 `METHOD_NOT_FOUND` 而不是成功空列表；治理层诊断不再反向依赖协议层。
- 变更（测试出站策略）：本机测试进程可显式设置 `-Dpw.mcp.outbound.testAllowLoopback=true`，仅放行 `localhost` / `*.localhost` 与回环 IP（如 `127.0.0.1`、`::1`），非回环 IP 仍拦截；生产默认关闭，且不要在生产 MCP 配置中设置该开关。`file://` 仍按既有约定由测试自己声明 `-Dpw.mcp.outbound.schemes` 与 `pw.mcp.outbound.fileRoots`，不放宽生产侧 fixture 根约束。
- 变更（模块边界）：MCP stdio 桥、治理/审计、签名分发与 IDE 装配逻辑从 `pw-agent-analysis` 拆到独立模块 `pw-mcp-runtime`；Java 包名 `framework.bridge.mcp`、工具契约、配置键与 CLI / IDE 使用方式保持不变。`pw-cli` 与 `pw-mcp-maven-plugin` 改为依赖新模块，`pw-codegen` / `pw-web-ui` 仅在端到端测试中使用它；直接依赖 `pw-agent-analysis` 获取 MCP 运行时的业务工程需改为 `pw-mcp-runtime`。
- 变更（MCP 能力面评审）：`initialize.instructions` 的工具清单改由 `McpToolCatalog.tools()` 生成，与 `tools/list` 同源，不再手写漏项；`nls op=reload` 的操作与前后目录摘要进审计 metadata；参数非法仍回 `-32602`，语义定位失败改回 `isError=true` 的工具结果并附 `found=false` / 候选，避免模型把「没找到元素」误判成 schema 写错。
- 变更：业务页面文案的**配置错误不再让桥起不来**。`-Dpw.mcp.pageNls.dir` / `.file` 指向不存在的路径、或 JSON 语法坏了，此前抛 `IllegalStateException` 让 `McpStdioServer` 启动即失败；现在降级为空表并把原因带进 `Bundle.problem()`，由 stderr 横幅、`nls op=list` 的 `problem` 字段与 `pw doctor` 三处同时暴露（`hint()` 也优先复述该原因）。
- 变更：治理主体（`principal`）**没配置时落 OS 登录名**（`System.getProperty("user.name")`），不再拒绝启动；四级顺序为 `--principal` → `-Dpw.mcp.governance.principal` → `PW_MCP_GOVERNANCE_PRINCIPAL` → `user.name`，与 `pw setup` 写进桥脚本的默认值同源，审计里的主体因此与 IDE 桥脚本对得上。只有连 `user.name` 都取不到才失败。
- 变更（MCP 第六轮复审）：`snapshot` 的 `maxElements` **默认值与上限拆开**——默认仍是 200（不传参的客户端行为与字节完全不变），显式请求可到 500。此前一个常量身兼两职，"想一次看更多"只能靠改全局默认值，成本被摊给所有客户端；`tools/list` schema 同步给出 `default` 与 `maximum`。
- 变更（MCP 第六轮复审）：`snapshot` 的**分页口径恒在**——`totalElements` / `cappedByLimit` 每页都带（未截断时 `cappedByLimit=false` 且 `totalElements == total`），客户端不必靠"字段在不在"推断页面是否被截断；`elementLimit` / `duplicatedScope` / `suggestion` 仍只在真超限时出现。
- 修正（MCP 第五轮复审 P0）：**空闲复位不再置毒**。此前 `pw/inflight/reset` 在没有在途调用时也会换执行器并置毒，一次无意义的复位就让浏览器侧永久不可用；现在无在途调用直接返回 `reset:false`（不计数、不换执行器、不置毒），只有真正放弃运行中的调用才置毒。置毒后 `tools/list` **不再列出浏览器工具**，写类工具也不会再生成待签核事项（避免"白签"）。
- 修正（MCP 第五轮复审 P1）：复位单独记 `RESET` 审计（不再与 `TIMEOUT` 混用）；`pw` 的 stdout/stderr 改按控制台编码分流（交互终端跟随控制台，重定向钉 UTF-8），cp936 窗口不再乱码；超限分页的 `truncatedForMcp` 翻到保留段末尾仍为 `true`；启动提示首选 `pw setup` 生成审批密钥，只把 `browserWrite=DENY` 留作"确实想禁用写动作"的次选。

- 修正（MCP 第四轮复审 P0）：**「把写动作关掉」不再让桥起不来**。`browserWrite=DENY` / `ALLOW` 且配置了 `approvalFile` 时，此前构造器要求必须有签名密钥、而 `fromEnvironment` 在这两种策略下又不去读密钥——「关掉写动作」这个合规评审最常要求的一步等于让桥拒绝启动，报错还指向「签名密钥」，运维补完密钥仍报同样的错。现改为「只有 `ASK` 且真的要签核时才要求密钥」，`DENY` / `ALLOW` 下审批文件只作留档、不参与判定；`pw doctor` 对每种策略 × 文件组合都给出正确判定。
- 修正（MCP 第四轮复审 P0）：**复位不再悄悄打破「单线程串行」前提**。`pw/inflight/reset` 放弃卡死的 worker 时，新 worker 拿到的仍是同一个适配器与同一个页面——两个线程同时驱动一个页面会让快照缓存与 `ref` 索引失效。现复位后**浏览器侧置毒**（浏览器类工具一律拒绝并提示重启服务，文本类工具不受影响），复位次数有上限（每进程 3 次），被遗弃的 worker 单独记一条审计。
- 修正（MCP 第四轮复审 P1）：**审批指纹改按参数原始字节的 SHA-256 计算**，脱敏只用于审计与 pending 展示。此前指纹算在脱敏后的文本上，URL 里只有 token 不同的两次请求会得到同一指纹（一次批准覆盖任意 token），超长参数第 1001 字符之后的差异也被截断——绑定被削弱了。
- 修正（MCP 第四轮复审 P1）：**待签核窗口与授权有效期解耦**。待签核窗口（`-Dpw.mcp.governance.approvalTtlMillis`）默认由 2 分钟改为 **30 分钟**（人读完参数摘要再签核，往往已经离开工位），签核后授权能活多久由 `pw approve --ttl` 决定（默认 5 分钟）。`--ttl` 超过待签核事项的剩余有效期时**报错而不是静默截断**——此前会签出「以为批了 5 分钟、实际只活 3 秒」的授权。
- 修正（MCP 第四轮复审 P2）：**快照载荷瘦身**。元素里与页级 `defaults` 相同的字段（`visible` / `enabled` / `depth` / `frame` / `context`）一律省略，`text` 与 `name` 相同时也不重复传输（页级 `textFallback="name"` 声明该约定），`defaults` 与 `textFallback` 每页都带，翻到第几页都能独立解读。实测 5000 元素整份快照的出站总字节从约 800 KB 降到约 485 KB（约 −39%）。
- 修正（MCP 第四轮复审 P2）：**快照总元素数加硬上限**（20000）。超限时 `complete=false` 并给出 `totalElements` / `elementLimit` / `cappedByLimit` 与「按区域或滚动分次抓」的建议——超大页面不再把桥撑到 OOM，也不让模型收到一份读不完的清单。
- 修正（MCP 第四轮复审 P2）：**快照缓存 TTL 由 30 秒改为 5 分钟**，与模型翻页的往返时间对齐（间隔常常超过 30 秒，缓存过期就等于整份快照被重新观测一次，缓存形同虚设）；响应新增 `recaptured` 标记这一页是否重新采集，缓存过期重采时为 `true`。
- 修正（MCP 第四轮复审 P3）：**超时改回 tool result 而不是 JSON-RPC 错误**。超时不是协议错误——请求合法，只是没在 deadline 内回来。现返回 `isError=true` 的工具结果，`content` 与 `structuredContent` 都带 `timedOut` / `resultUnknown` / `timeoutMillis` / 工具名，模型能区分「工具坏了」与「可能已生效、结果未知」并据此先核对页面状态，而不是盲目重试。
- 修正（MCP 第四轮复审 P3）：**启动失败时 stderr 首行给可执行提示**（`[mcp] startup failed: <该做什么>`，第二行才是原始异常），覆盖浏览器宿主缺失、治理配置不一致、principal 缺失、审计目录不可写等情形；`pw` 的 stdout / stderr 改为**固定按 UTF-8 字节写出**，重定向到文件或接管道时中文不再乱码。

- 修正（MCP 第三轮复审）：`snapshot` 分页补**版本令牌**——首页返回 `snapshotId`（`digest` 前 16 位），`offset > 0` 必须回传，版本不符返回 `-32602`（`snapshot changed; restart paging`），元素插入/删除导致的跨页静默漏项从此可检测；同一版本命中缓存（TTL 见下方第四轮复审条目），后续页不再重采页面、不再重发 `textSummary` / `duplicateGroups`（`omitted` 声明省略项）。`tools/list` 的 snapshot 描述同步说明分页与令牌，不再让模型以为「最多只有 200 个节点」。
- 修正（MCP 第三轮复审）：审计与治理的四个缺陷——① 超时写入独立的 `TIMEOUT` 决策与汇总桶，不再冒充 `DENY`/未执行；② 审计写失败只向 stderr 告警，**不把已完成的动作翻转成 `-32603`**；③ 审计每个事件立即 `force`，轮转保留 5 代（`.1` 最新）而不是反复覆盖同一份 `.1`；④ `McpGovernanceConfig.toString()` 掩码签名密钥，异常上下文与 debug dump 不再带走密钥。
- 修正（MCP 第三轮复审）：审批链路的身份门与并发缺陷——`browserWrite=ASK` 且未配置审批文件时**启动即失败**（不再静默退回进程内存储）；`pw setup` 新增 `--approval-file` 并生成/复用 `~/.pw/approval.key`（`rw-------`）；审批文件读改写改走「JVM 内按路径加锁 + 文件锁」，同 JVM 多实例不再抛 `OverlappingFileLockException`；pending ID 由工具 + 请求指纹派生，模型重试只刷新同一条；`InMemoryApprovalStore.put` 与文件存储同口径，拒绝桥侧自签 grant。
- 修正（MCP 第三轮复审）：审批留痕与可读性——grant 增加 `signer`（参与 HMAC，改名字即验签失败），`pw approve --signer` 缺省取本机账户名；审批后放行的审计事件带 `approver`，能回答「谁批的」；pending 增加脱敏后的参数摘要（≤200 字），`pw approve --list` 同时列出待签核事项与签核命令，人不必盲签或依赖模型转述 ID。
- 修正（MCP 第三轮复审）：`check` 回传计划不再 best-effort 回退——只有真正通过 `StepPlan.parse` 的 JSON 才算计划，避免把「长得像计划」的对象交给下游或独立调用方。
- 修正（MCP 第三轮复审）：卡死的工具调用可显式复位——发送 `pw/inflight/reset` 会放弃占着执行位的 worker、换新执行器并清在途标志（旧线程的迟到结果仍写审计并标 `lateCompletion`），不再只能重启桥。

- 修正（MCP 复核）：`snapshot` 支持 `maxElements`（1–200）与 `offset` 分页——此前一个参数都不收，大页面第 201 个元素永远拿不到；`total` / `returned` / `truncatedForMcp` 据 `offset + returned` 续页。`tools/list` 的 schema 属性改为按名称排序（`Set.of` 的迭代顺序每次启动都不同，同一份代码两次输出不再可比）。助手回文里有多段 JSON 时，`check` 与 `SuggestionIntake.parseSuggestion` 改为按花括号平衡切出候选、取首个通过 `StepPlan.parse` 的片段，不再把两段拼成非法文本；回传的 `plan` 与门禁认的是同一段。
- `pw setup` 新增 `--principal <name>`：把治理主体写进桥脚本的 `-Dpw.mcp.governance.principal`（缺省依次取同名系统属性、`PW_MCP_GOVERNANCE_PRINCIPAL`，最后回退当前系统用户名并归一字符集）。此前生成的脚本必然在启动时被「principal 缺失」挡住，`pw setup` 却没有任何入口能补上；`pw doctor` 同步改为优先读桥脚本里的主体，不再要求当前进程另外配置。
- `pw` 的产物与运行时**全部移出 `target/`**：`pw gen` 草稿、`pw run` 日志、`pw audit` 汇总、`pw check` 报告统一落工程根 `tmp/`（`tmp/pw-run/<runId>/`、`tmp/pw-check/<runId>/`，已 gitignore），`mvn clean` 不再连带清掉这些证据；运行时 classpath 从 `pw-cli/target/lib` 迁到用户目录 `~/.pw/lib`（`PW_HOME` / `-Dpw.home` 可覆盖），多个工程共用一份，`mvn clean` 不会把它删掉。`install.cmd` 负责构建并安装，新增等价的 `install.sh`；`pw setup` 生成的 `mcp-server.cmd` / `.sh` 与 `pw doctor` 同步指向该目录，缺失时仍是阻塞项。
- MCP 审批改为**两方签核**（评审基线 490cfd72）：桥的 ASK 只登记待签核事项，不再写出可消费授权；`pw approve --pending <id>` 从 pending 读工具名与指纹，用服务端密钥（`pw.mcp.governance.approvalSigningKey` / `PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY`）签发一次性 grant，未签名或签名不符的授权一律不可消费；审批文件读改带文件锁，过期条目在写入时压实。ASK / DENY 改为 `isError=false` + 结构化 reason（含 `requestFingerprint`、`approvalCli`）——模型看到的是「待签核 / 被拒绝」而不是「工具坏了」。同步：未配置 principal 时桥拒绝启动、工具执行异常也写审计、超时审计标记 `resultUnknown` 并保留迟到结果（`lateCompletion`）、写工具 annotations 如实标注 `destructiveHint`、`tools/list` 的 action enum 顺序固定、`-Pdist` 补 `ServicesResourceTransformer` 并过滤签名文件。
- MCP 桥按独立评审修复（评审基线 9ced2c9c，只采纳经代码核对成立的条目）：协议版本协商（回显客户端请求版本，不兼容回退到 2025-11-25）；单帧 2MB 上限 + 工具调用 deadline（maxExecutionMillis 首次生效，超时写审计且 ping 不被拖死）；新增 pw approve 与跨进程文件审批存储（ASK 档此前无人类签核入口）；只读工具带 annotations、action 带 enum；-Dpw.e2e.required=true 时 E2E 不静默跳过；serverInfo.version 从构建资源读而非硬编码，新增可选 -Pdist fat-jar，临时骨架文件权限收紧。评审的 P0-2 经核对不成立（McpProtocol:83 已处理 id==null），未据此改动。
- 修正：`pw gen --function` 生成的 Steps 类首行标记与覆盖守卫认的规范标记不一致，导致**同一功能第二次生成必然被拒**（报"拒绝覆盖非生成产物"）——「生成 → 改需求/案例表 → 再生成」这条主流程此前是断的。现按生成标记统一。
- 修正：接口案例表解析把文件里的**文档标题 / 章节标题**当成接口标题（第一行就报"标题必须写成 METHOD /path"，报错指向的是使用者写对了的东西）。现按标题**形状**判定接口段；章节标题下的表格没有接口归属时明确报错，不再静默算到上一个接口头上（期望值张冠李戴比直接报错更难发现）。
- `pw run` 的缺省用例工程改为 **fail-closed**：不带 `--module` 时只认 `test-automation/`，不存在即退出 2 并提示用 `--module <dir>`。此前会静默回退到仓库根——那会把「框架自测全绿」当成「业务用例全绿」报给使用者。要跑框架自检须显式 `--module .`。
- `docs/usage` 快速开始新增 `pw init` 一步（§2 目录约定、§3 分步表、§16.3 子命令表、§16.5 典型用法同步）；§16.3 中 `pw run`「缺省没有则用仓库根」的旧说法已改正。
- 根 `README.md` 的文档段改为指向 `docs/README.md` 总索引。
- 修正：`DriverChannelContainmentTest` 用「任务体 2 秒后自然结束」来模拟「收不掉的在途调用」，该期限一旦成为场景前提，主机被抢占、观察点被推迟到期限之后时动作已结束，被测实现会合法地走自愈分支，断言就把「机器慢」报成语义错（全量 `mvn verify` 已实测到一次）。改为任务体只由用例的 `stop` 决定何时结束，并以「任务体是否仍在执行」作判据，场景不成立时按既有约定重试而不是断言失败。
- 修正：`pw-cli` 新增代码的 SpotBugs `NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE`（`Path.getParent()` / `getFileName()` 的可空返回值被直接解引用）：覆盖率模块改取「相对根目录的路径」，文档检查把父目录写成显式前提，测试里改为直接建目标目录。
- 修复 `CucumberWithPw` 的 features 根目录注入从未生效：① 它注入的 `cucumber.options` 在 Cucumber 7 已被移除；② 默认值取的是 `resolve(key, null)`，注册表里的 `src/test/resources/features` 根本没被读到。两者叠加的表现是「0 个用例 + 构建成功」——最难察觉的假绿（在 `pw init` 生成的工程上实测到）。现改为注入 `cucumber.features`，并让位于三类显式配置：命令行/系统属性已给 `cucumber.features`、Runner 的 `@CucumberOptions` 已声明 `features`、配置指向的目录不存在（此时注入会让 Runner 初始化直接失败）。
- 修正：生成的 Glue 为同一模式注册了**多个**步骤方法（需求里有两个字段就有两条 fill，方法名靠加序号区分）。Cucumber 拒绝歧义模式，会在注册阶段抛 `DuplicateStepDefinition`——后果是**整个套件起不来**（连与它无关的用例也一起报错），而不是那一条用例失败。现改为同一模式只注册一次，feature 里两行各自把实参带进来。
- 修正：生成的 Steps 在**构造期**就取 `StepPlanActionSink`（`requireCurrent()`），而 sink 只在语义 Agent 启用时才有。于是还没轮到执行的一个草稿 feature 会在 Glue 构造时抛异常，Cucumber 的 ObjectFactory 随之失败——**整个套件起不来**。现改为按需取 sink：失败推迟到真正执行那一步，且错误信息直接说明怎么开启。
- 修正：XXE 加固的用例用纯数字 `777` 作「外部文件内容」的哨兵，而失败消息里带着报告文件的路径，路径里含 JUnit 随机临时目录名（`junit<随机数字>`）——随机数偶然出现同样的数字时（约 1/60）就误判成「实体被取回」，表现为与被测行为无关的偶发红灯。哨兵改为含字母的串（不与随机数字碰撞），判定改为遍历整条异常链（泄漏更可能发生在被包装的那一层），并新增 `SafeXmlTest`：把实体放在**元素内容**里——原先放在属性值里会被 XML 规范直接拒绝，那样的断言即使删掉全部加固也照样通过，是恒真的安慰。
- 修正：`docs/README.md` 此前登记的 `standards/`、`templates/`、`report-alignment/`、`pw-codegen-v3/` 与 `tools/check_doc_standard.py` 从未入库（10 条死链、一个不存在的门禁）；索引改为只登记真实文件，死链检查并入 `pw check`。
- 修正：README 声称的 `-Pparallel -Dparallelism=4 -DmaxPoolSize=8` 不存在——仓库没有该 profile，配置键实际是 `framework.playwright.concurrent.parallelism` 与 `framework.playwright.concurrent.max`。
- 修复 README 技术栈表中 Cucumber 版本与根 `pom.xml` 不一致的问题（7.31.0 → 7.34.9）。
- 架构图资源归位到 `docs/architecture/assets/`，与文档中的 `assets/` 引用路径对齐（此前存在真实断链）。
- WebMCP 列举与调用支持子 frame：工具带 `frame`（`main` / `frame-N`）与 `frameUrl`，结果给出 `frames` / `framesScanned` / `framesFailed`；`call_webmcp_tool` 新增可选参数 `frame`，同名跨 frame 未点名时返回 `ambiguous=true` 与候选 `frames` 而非猜测；调用前重新列举校验注册态与 frame 身份，注销或身份变化即驱逐该条并要求重新列举；不支持非主 frame 调用的通道返回结构化失败，不退化成主 frame 执行。
- 审计事件在「审批后放行」时记录被消费的 `approvalId`（此前只有签发时才有），使「签发了多少 / 真正用了多少」可由审计直接统计。

### 破坏性变更

- MCP `snapshot` 的**元素结构改为「缺省即默认」**：元素里与页级 `defaults` 相同的字段不再逐个出现（`visible` / `enabled` / `depth` / `frame` / `context`），`text` 与 `name` 相同时也不再重复传输。客户端必须按「读到缺省就取同页 `defaults` 里的值」解读；每页都带 `defaults` 与 `textFallback="name"`，翻到第几页都能独立解读。响应新增 `recaptured`（这一页是否重新采集）与超限时的 `totalElements` / `elementLimit` / `cappedByLimit` / `suggestion`。
- MCP **工具调用超时不再回 JSON-RPC 错误帧**，改回 `isError=true` 的 tool result（`content` 与 `structuredContent` 带 `timedOut` / `resultUnknown`）。按 JSON-RPC `error` 字段判失败的客户端需改为读工具结果。
- `pw/inflight/reset` **复位后浏览器类工具一律拒绝**（提示重启服务），文本类工具不受影响。此前复位后浏览器工具仍可用，但会有两个 worker 同时驱动同一个页面的风险。
- `pw init` 生成的骨架目录改为按功能组织：`src/test/resources/features/function/smoke.v1.feature` 与 `src/test/java/<pkg>/function/smoke/{glue,steps,page}/`（此前是 `features/smoke.feature` 与 `<pkg>/{glue,steps,pages}/`）。Runner 的 `glue` 相应指到**包根**而非 `package.glue`——按功能分子包后指窄了会漏掉其它功能的 Glue，表现为「用例跑了但步骤全未定义」。`pw gen` 的草稿模式产物位置不变。

## 迁移说明

- **无强制迁移**。
- 本地门禁用 `pw check`（Windows：`pw.cmd check`）：构建 + 覆盖率 + 文档相对链接，退出码即结论。文档只校验「相对链接可达」，不校验元数据格式——本仓库没有文档规范门禁，也没有豁免清单。
- 存量文档中引用了不存在的 `docs/architecture/assets/*.svg` 路径已修正为真实位置。

## 版本历史

> 早期版本的完整变更记录可查 git 历史（`git log --oneline`）。自本文件建立起的版本在此逐条记录。
