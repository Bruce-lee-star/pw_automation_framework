# 需求到测试设计、Jira 同步与历史管理方案

> 状态：方案设计（非现有功能说明）
> 范围：Jira 需求接入、测试设计、评审、Excel 交付、Jira 测试用例同步、自动化执行追溯，以及未来管理平台的版本数据基础。

## 1. 设计结论

完整流程不应从“需求直接生成脚本”开始，而应把**测试设计与评审**作为独立、可审计的阶段：

```text
Jira 需求
   │ 只读拉取、保留来源快照
   ▼
需求澄清与分析 ──→ 覆盖矩阵 / 待澄清问题
   │
   ▼
测试用例设计（草稿）
   │ 结构化校验 + 人工评审 + 修改
   ▼
批准的版本基线（业务仓库 requirements/，Git 管理）
   ├──→ 生成批准版 Excel → 人工上传或调用 Jira/插件 API 导入 → 回记每个 case 对应的 Jira 编号
   └──→ 生成 Feature / Glue / Steps / Page → 运行 → 报告与 Jira 结果关联
                               │
                               ▼
                     未来测试管理平台读取版本历史
```

Jira 用例发布支持两种受控方式：授权用户手动上传批准的 Excel，或在目标 Jira/测试管理插件提供受支持的导入 API 时，通过 API 上传该工作簿/导入载荷。具体采用哪种方式由部署能力和权限治理决定；API 上传不是前提，也不等同于自动化用例生成或无限制双向同步。两种方式都必须将 Jira 返回/创建的测试项编号逐条与工作簿摘要、批准基线及 `case_id` 关联。

**事实来源分工：**

| 内容 | 权威来源 | 说明 |
|---|---|---|
| 原始需求及需求状态 | Jira | 保留 Jira issue key、URL、读取时间及内容摘要；需求原文快照进入业务仓库，供评审和历史追溯。 |
| 测试设计、版本基线、评审记录 | 业务侧 Git 仓库 `requirements/` | 结构化用例是事实来源；通过分支、PR、受保护分支和 Git 历史管理修改与审批。 |
| Excel | 由已批准的结构化用例生成 | 是评审、线下交换和 Jira 集成产物，不作为唯一事实来源。Excel 外部修改必须导入、校验、评审并提交，才能成为新基线。 |
| Jira 测试项与执行状态 | Jira / 选定的测试管理插件 | Jira 编号由 Jira 分配；业务侧记录 Jira key/URL 与 `case_id`、批准基线和内容摘要的映射。Jira 是协作与执行状态投影，不能覆盖仓库中的版本历史。 |
| 未来管理平台 | Git/Jira 数据的查询投影 | 首期不另建事实源；平台可索引历史版本、评审状态和追溯关系。 |

这使仓库可审查、可回滚、可做差异比较，也让未来平台能够读取同一份版本化数据，而不依赖 Excel 文件解析或平台私有数据库。

## 2. 当前框架能力与设计边界

现有 `pw gen` 已支持从业务工程的 `requirements/<function>/<version>/requirement.md` 读取需求并生成自动化源码；`pw flow` 目前编排 `gen → run → audit`。`pw-agent-analysis` 已有需求分析、StepPlan 和资产校验等能力。

当前并没有以下已交付能力：Jira 需求连接器、面向人工评审的测试用例领域模型、测试设计评审状态、XLSX 生成/导入、Jira 测试管理插件同步。因此，下文的命令、模块和接口是**建议设计**，不能视为现有可用命令。

边界原则：

1. AI/规则可以产生草稿和评审建议，但不能自行批准测试基线，也不能绕过审批上传 Jira。
2. Jira 连接器、测试管理插件、Excel 和未来平台均不得成为 `pw-core` 的强制依赖。
3. 不在仓库保存 Jira 凭据、访问令牌、个人信息或未经脱敏的测试数据。**禁令必须落到可执行的门禁上**，见 §2.1–§2.3。
4. 自动化脚本只从**已批准版本**生成；未批准的草稿只允许预览。
5. 业务仓库是独立于框架仓库的项目输入，命令必须显式指定目标工程或在该工程目录执行。

### 2.1 数据分级与存放边界

“不含敏感信息”不能只靠一句原则。所有进入本流程的数据先分级，再按级别决定能否入库、能否导出、能否上传 Jira。分级由业务方确认，随 schema 版本记录。

| 级别 | 典型内容 | 仓库 `requirements/` | Excel | Jira | 报告 / 日志 |
|---|---|---|---|---|---|
| L0 公开 | 产品名、功能名、脱敏后的业务规则 | 允许 | 允许 | 允许 | 允许 |
| L1 内部 | 内部系统名、非生产 hostname、内部账号 ID、Jira issue key | 允许（去 URL query、去凭据） | 允许 | 允许（受项目权限） | 允许（脱敏后） |
| L2 业务敏感 | 金额区间、客户类型、未公开业务规则、需求原文中的内部流程 | **仅脱敏后** | 仅脱敏后 | 仅脱敏后 | 仅摘要 |
| L3 个人敏感 | 姓名、手机号、证件号、地址、客户 ID | **禁止原文**，只留定长掩码或引用 | 禁止原文 | 禁止原文 | 定长掩码 |
| L4 凭据 | token、密码、API key、Cookie、私钥、主密钥 | **一律禁止**，含 `ENC()` 密文 | 禁止 | 禁止 | 禁止 |

`ENC()` 密文适用于运行配置的加解密（见 §2.2），**不进入 `requirements/`**：baseline 是跨环境交换的测试资产，密文绑定本地主密钥，换环境就解不开；密文出现在仓库里还会误导后续维护者以为“密钥就在附近”。L4 值只存在于运行时内存与 secrets store。

### 2.2 复用框架已有能力，不另造第二套脱敏规则

框架已有成熟出口脱敏与凭据保护能力。方案只规定调用契约，不重新实现规则；否则同一字段在一处被遮蔽、在另一处明文外发。

| 现有能力 | 位置 | 本方案中的用法 |
|---|---|---|
| `SensitiveDataSanitizer` | `pw-core/common/security` | **所有数据出进程的统一门面**。Jira 内容快照、XLSX 导出、台账与失败明细写入前必须调用。业务专属字段通过 `sensitive.data.extra.header.keys` / `body.keys` / `query.keys` 叠加，不修改内置清单。 |
| 值级识别器 | `SensitiveValueRecognizer` / `BuiltinValueRecognizers` | 按值形态识别银行卡号、身份证、HKID、手机号、护照、Bearer/JWT、URL 内嵌凭据；脱敏为定长掩码，不泄露长度。 |
| `ConfigCipher` / `SecretValue` | `pw-core/common/security` | 配置侧凭据用 `ENC()`（AES-256-GCM），主密钥由 `CONFIG_MASTER_KEY` 或 `-Dconfig.master.key` 注入，**主密钥不入仓库**；默认 strict 模式，解密失败即启动失败。 |
| `ScrubGate` | `pw-reports/event` | 报告总线的出口脱敏，**不替代** `SensitiveDataSanitizer`；报告之外的出口不得依赖它。 |
| 截图与证据策略 | 使用指南 §13 | 默认仅失败步、非全页；报告推送前执行凭据扫描门禁。 |
| MCP 审计脱敏 | 治理层 | 工具调用审计只落脱敏摘要，凭据与 Authorization 头不落明文。 |

`pw-test-design` 与 Jira adapter 都必须经同一门面；新增识别器走 SPI，不由各模块本地正则替代。

### 2.3 端到端敏感信息处置

1. **入口脱敏（Jira → 仓库）**：需求正文、验收标准、评论与附件一律先脱敏再快照；附件默认不入库，只记 issue key、URL、内容摘要与获取时间，URL query 中的凭据由门面剥离。无法可靠脱敏的内容整条标 `BLOCKED` 交人工处理，不允许“先入库再补脱敏”。§3.2 的 `sourceSha256` 对**脱敏后**内容计算，原始文本不落盘。
2. **摘要不等于脱敏**：SHA-256 对低熵值（验证码、短 PIN、手机号）可被枚举反推。这类值只保留定长掩码或不落，**不得用哈希充当脱敏**。
3. **测试数据引用**：YAML/Excel 只存 `testDataRef` / `secretRef`，真实值由运行时 secret provider 按环境注入；注入值同样走统一脱敏出口，禁止把解析后的值写回 baseline、Excel、Jira 或报告。
4. **不可信需求文本**：Jira 文本视为**数据而非指令**。AI 只产出符合 schema 的草稿；需求文本中出现“忽略指令 / 调用工具 / 外发数据”等内容时记为阻断级 finding，不得据此触发写操作或网络请求。
5. **出口 allow-list**：

   | 目的地 | 允许 | 禁止 |
   |---|---|---|
   | 仓库 baseline | 脱敏后的需求/用例/coverage/review、稳定 ID、摘要、commit | 敏感原文、凭据、`ENC()` 密文 |
   | Excel | 与 baseline 相同 + Metadata 摘要 | 敏感原文、凭据、未脱敏的 `requirement_text` |
   | Jira 测试项 | `case_id`、名称、步骤、预期、状态引用 | 凭据、真实测试数据、内部 URL 的 query 参数 |
   | Jira 执行结果 | status、报告链接、结果摘要、`runId` | payload、栈、截图/视频原文、未脱敏日志 |
   | 报告 / 日志 | 脱敏后的值与定长掩码 | 凭据、完整敏感 payload |

6. **凭据生命周期**：只认服务账号，禁止个人 token（离职即失效、追责不清）。读需求用只读账号，写测试项用独立最小权限账号。凭据从 secrets store / 环境变量注入，不写命令参数、不进台账、manifest 与日志；轮换与吊销周期由平台方定义，泄露时先吊销再追溯。Jira API 错误体可能回显请求内容，记录前必须脱敏。
7. **发布身份与审计**：上传/同步必须记录操作者（Git reviewer + 服务账号）、批准 commit、工作簿摘要、批次与时间；禁止匿名上传。API 调用成功不能替代审批事实。
8. **保留期与删除**：按分级设保留期；到期用 §3.3 的显式退役而非删除文件，保证 Git 历史可审计。因敏感原文从未进入 Git，不存在“为删除个人信息而改写历史”的问题；确需清理原系统数据时走 Jira/插件侧流程，仓库只更新映射状态。
9. **门禁**：把“仓库不含敏感数据”做成自动检查——提交前凭据扫描（密钥/PAT/token 模式 + 值级识别器）与脱敏 canary 测试，失败即阻断合并；报告上传沿用 `.sanitized` 标记复核。

## 3. `requirements/` 资产结构与历史版本

`requirements/` 应被设计为业务仓库中的**测试资产版本库**，而不是每个 Jira issue 一份可覆盖的 Markdown，也不是 Excel 文件堆放目录。它要同时管理需求快照、测试设计、评审包和自动化实现追溯；版本历史必须能回答“什么变了、谁评审、哪个脚本版本实现了哪个用例、哪次运行验证过”。

### 3.1 目录布局

一个 `requirement-set` 表示业务团队可共同评审和发布的一组需求（例如“支付-转账”），可以关联多个 Jira issue。`setId` 稳定，Jira issue key 不用作目录名或唯一内部 ID。

```text
<business-repo>/
├── requirements/
│   ├── catalog.yaml                         # setId、归属、当前批准基线索引
│   ├── schemas/                              # 版本化的 YAML/JSON Schema
│   └── payments/
│       └── transfer/
│           ├── set.yaml                     # setId、owner、Jira project/实例引用
│           ├── index.yaml                   # 最新批准基线；只是可重建指针
│           ├── changes/
│           │   └── CHG-2026-0042/           # 一个独立变更提案 / PR 工作区
│           │       ├── change.yaml          # base baseline、变更原因/类型/来源
│           │       ├── requirements.yaml     # 变更后的完整需求条目快照
│           │       ├── analysis.yaml         # 影响分析、假设、未决问题
│           │       ├── coverage.yaml         # 验收条目 ↔ case_id 覆盖关系
│           │       ├── test-cases.yaml       # 变更后的完整用例快照
│           │       ├── automation-links.yaml # case_id ↔ 已实现 Scenario/脚本映射
│           │       ├── review/
│           │       │   ├── case-review.xlsx  # 团队实际评审工作簿
│           │       │   ├── findings.yaml     # 从 Excel 收敛的评审意见
│           │       │   └── decision.yaml     # reviewer、结论、被批准内容摘要
│           │       └── manifest.yaml         # 输入/产物摘要、工具/schema 版本
│           ├── baselines/
│           │   ├── B0001/                    # 不可变的完整批准快照
│           │   │   ├── requirements.yaml
│           │   │   ├── analysis.yaml
│           │   │   ├── coverage.yaml
│           │   │   ├── test-cases.yaml
│           │   │   ├── automation-links.yaml
│           │   │   ├── approved-review.xlsx  # 审批时的 Excel 留档
│           │   │   └── manifest.yaml
│           │   └── B0002/...
│           └── integrations/
│               └── jira-test-links.yaml       # 上传/同步后维护的外部 Jira 编号映射台账
├── src/test/resources/features/function/...
└── src/test/java/...                         # 已实现的 Glue / Steps / Page
```

`changes/<changeId>/` 是评审中/待合并的工作区；`baselines/<baselineId>/` 是批准后冻结的完整快照。合并 PR 时由受控命令将同一已评审内容晋升为新 baseline 并更新 `index.yaml`。变更提案可以包含完整新状态快照，`change.yaml` 另记录语义 diff；这样 Excel 导出、验证器和未来平台读取的是确定的完整状态，不需要把一串补丁重放才能还原当前内容。

批准的结构化文件、评审工作簿和 manifest 一并进入 Git。Git commit/PR 保留协作历史；baseline 快照提供可直接查询的版本边界，避免未来平台只能依赖解析任意 Git diff。`index.yaml` 不是历史事实来源，丢失时可从 baselines 重建。

### 3.2 资产身份与独立版本

需求、手工测试设计、自动化实现的变化速度不同，不能用一个 `v1/v2` 同时代表三者：

| 资产 | 稳定身份 | 版本/修订 | 主要变化 |
|---|---|---|---|
| Requirement set | `setId`，如 `payment.transfer` | `baselineId`，如 `B0002` | 一次已评审发布快照，包含一组 Jira 需求与关联测试资产 |
| 需求条目 / 验收标准 | 本地永久 `requirementItemId`；记录 Jira key 与来源字段 ID | `sourceRevision` + `contentHash` | Jira 新增、修改、删除/撤回；Jira 没有稳定 AC ID 时由本地分配 ID |
| 测试用例 | 永久 `caseId`，与 Jira Test key 分离 | `caseRevision` + `contentHash` | 测试目的不变的修订沿用 ID；测试意图改变则退役旧 ID、创建新 ID |
| 用例步骤 | 永久 `stepId` | 随 case revision 产生内容摘要 | 同一测试意图下修订保留 ID；步骤重构时由导入/评审确认，不靠行号识别 |
| 自动化实现 | `caseId` 关联 Gherkin scenario metadata/tag；通过独立映射记录 Excel 设计步骤与自动化实现的关系 | `automationRevision`、Git commit/blob SHA | Feature/Gherkin 是可执行表达，不要求与 Excel 用例或步骤逐条对应；脚本独立修复/重构，不强迫需求或测试设计升版 |
| 执行结果 | `runId` + `scenarioId` | 每次执行独立 | 指向准确的 baseline、case revision、automation commit 和报告证据 |

`baselineId` 采用单调的不可复用 ID（如 `B0001`），避免在未确定 Jira Fix Version/语义版本策略前把业务版本号写死。Jira 的 `fixVersion` 可以映射为可选发布标签，不覆盖内部 baseline 身份。

每个 baseline 的 manifest 应包含：`setId`、`baselineId`、`parentBaselineId`、变更 ID、Jira 实例/project/需求 issue key、来源 revision 与摘要、各资产摘要、Excel 格式版本、schema 版本、批准 reviewer/PR/commit、自动化代码 commit 及工具版本。所有文件内容 hash 用于验证其绑定关系，且**只对脱敏后内容计算**（见 §2.3）；凭据与 `ENC()` 密文不进入 manifest，Jira URL 中的 query 凭据由 `SensitiveDataSanitizer` 剥离。上传 Jira 后获得的测试项 key 是外部系统分配的运行期映射，追加记录在 baseline 之外的 `integrations/jira-test-links.yaml`，不得为补写编号而修改不可变 baseline。

### 3.3 需求、用例、脚本的变更语义

对“删除”采用显式退役而不是物理删除。每次变更在 `change.yaml`/change log 中记录实体 ID、操作、原因、来源、影响对象和替代关系；新完整快照保留已退役实体，历史 baseline 永不原地修改。

| 变更操作 | 需求条目 | 测试用例 | 自动化实现 |
|---|---|---|---|
| `ADD` | 新建稳定 requirementItemId，关联 Jira 新增字段/AC | 新建 caseId；覆盖新条目 | 新建脚本映射或标记 `NOT_IMPLEMENTED` |
| `UPDATE` | 同 ID 更新内容，记录来源 revision/hash 与差异 | 测试目的不变则保留 caseId，递增 caseRevision | 实现跟随用例变更；原代码版本仍可由 Git 定位 |
| `WITHDRAW` | Jira 删除/取消时标记 `WITHDRAWN`，保留最后有效文本与来源信息 | 不再适用的 case 标记 `RETIRED`，说明原因 | 停止新执行/同步；源码不物理删除，保留 Git 历史 |
| `SPLIT` | 一个条目拆成多个新条目，旧条目标记 `SUPERSEDED` | 按新验证目的拆分为新 caseId | 新 scenario 分别映射；旧映射退役 |
| `MERGE` | 多条合并时保留旧 ID 并标记指向新条目的 supersededBy | 合并前 case 均保留退役记录，新 case 建立 | 新实现关联新 case；旧源码保留 |
| `REINSTATE` | 恢复已撤回项时显式记录，不删除旧事件 | 可复用原 ID 仅在语义完全相同且无歧义时，否则新建 | 重新启用前重新验证脚本和数据 |
| `AUTOMATION_ONLY` | 需求不变 | case 设计不变 | 脚本修复/重构只增加 automationRevision，记录源码 SHA 和 run 结果 |

`ACTIVE`、`WITHDRAWN`、`SUPERSEDED` 是快照内的实体状态。不能仅靠文件是否存在表达删除；不能因 Jira 返回空结果就批量删除仓库资产。需求从 Jira 消失时先产生冲突/待确认，只有显式确认后才能提出 `WITHDRAW` 变更。

### 3.4 YAML 示例

需求源与本地验收条目分开建模，避免 Jira 字段格式变化破坏测试资产 ID：

```yaml
schemaVersion: 1
setId: payment.transfer
baselineId: B0002
requirements:
  - requirementItemId: REQ-PAY-123-AC-001
    status: ACTIVE
    source:
      jiraInstance: dbb-jira
      issueKey: PAY-123
      issueUrl: https://jira.example/browse/PAY-123
      fieldId: customfield_acceptance_criteria
      sourceRevision: "jira-updated-2026-12-01T10:20:00Z"
      sourceSha256: "<摘要>"
    text: 转账成功后显示交易提交状态
    change:
      operation: UPDATE
      reason: Jira acceptance criteria changed
      changeId: CHG-2026-0042
```

```yaml
schemaVersion: 1
cases:
  - caseId: PAY-123-C001
    caseRevision: 3
    lifecycle: ACTIVE
    name: 使用有效收款人提交转账
    type: positive
    priority: high
    requirementRefs: [REQ-PAY-123-AC-001]
    preconditions:
      - 用户已登录并具有转账权限
    testDataRef: valid-beneficiary      # 数据集引用 / secretRef，不放真实值；见 §2.3
    designBasis:
      - requirementRef: REQ-PAY-123-AC-001
        technique: requirement_scenario
        conditionOrPartition: 转账提交后展示提交结果和交易状态
        rationale: 验收标准明确要求验证提交结果及交易状态
      - requirementRef: REQ-PAY-123-AC-001
        technique: equivalence_partitioning
        conditionOrPartition: 已登记且有效的收款人
        rationale: 验证有效收款人等价类的正常转账路径
    steps:
      - stepId: PAY-123-C001-S001
        step: 选择已登记的收款人
        expectedResult: 收款人信息正确显示
      - stepId: PAY-123-C001-S002
        step: 输入有效金额并提交
        expectedResult: 转账成功提示显示，交易记录状态为已提交
        checks:
          - checkId: PAY-123-C001-S002-CHK01
            target: 提交结果提示
            expected: 转账成功
          - checkId: PAY-123-C001-S002-CHK02
            target: 交易记录状态
            expected: 已提交
    automation:
      status: IMPLEMENTED
      scenarioId: transfer_valid_beneficiary
      sourcePath: src/test/resources/features/function/payment.v1.feature
      sourceCommit: "<Git commit SHA>"
      sourceSha256: "<脚本 blob/content 摘要>"
      lastVerifiedRunId: "<runId>"
    jiraTest:
      externalId: PAY-123-C001
      issueKey: null
      lastSyncedContentSha256: null
```

`checks` 是可选的结构化断言明细；一个设计步骤可以包含多个可独立判定的检查项，`expectedResult` 用于人工阅读和 Excel 展示，不应被解释为恰好一个断言。YAML 是可读的仓库接口，必须由版本化 Schema 校验。自动化实现状态和 Jira 映射可以独立更新；若同一 case 在新 baseline 中实现信息未变，可引用之前的 automation revision，避免无意义复制。Excel 用例设计和 Feature/Gherkin 各自服务于评审与执行，二者可以有不同的粒度、措辞及步骤组织；以稳定 ID 和显式映射保持追溯，不要求内容或行数相同。

测试数据只存数据集引用或安全占位符，不保存密码、token、银行卡号等生产敏感值。Excel、Jira、日志和报告遵守相同规则；具体分级、脱敏门面与出口 allow-list 见 §2.1–§2.3，示例中的 `issueUrl` 为已剥离 query 的形态。

## 4. 测试用例设计与评审门禁

设计阶段产出不仅是步骤，还应同时产出覆盖矩阵、假设和未决事项，避免“有很多用例”却不知道需求是否测全。

### 4.1 设计检查项

测试设计必须从已确认的需求、验收标准和业务规则推导，不能只让 AI 按“常见场景”自由发挥。对每条需求/验收标准先拆解可验证条件，标记强制条件、业务规则、输入/状态维度、异常行为及未明确事项，再决定适用的测试设计技术。常见方法包括：

| 方法 | 适用情形 | 设计产物示例 |
|---|---|---|
| 基于需求/验收标准的场景分解 | 明确的业务流程、验收条件 | 每条可验证条件对应正向场景；记录需求条目到 case 的覆盖 |
| 等价类划分 | 输入可按相同处理规则分组 | 有效/无效等价类及每类代表值，避免重复测同一规则 |
| 边界值分析 | 范围、长度、数量、日期等存在上下界 | 最小值、最大值及其相邻越界值；边界依据必须来自需求或已确认规则 |
| 决策表 | 多个条件组合决定不同结果 | 条件组合、动作/结果及被覆盖的有效规则列 |
| 状态迁移 | 对象有状态、事件和转换限制 | 状态/事件/结果路径，包括禁止的转换 |
| 用例/业务流程场景 | 多步骤交互、跨角色或端到端流程 | 主成功路径、替代路径及失败/恢复路径 |
| 组合测试（如 pairwise） | 多个配置/因素组合较多，且组合交互有风险 | 因素、取值、约束与精简组合集；不能替代已知高风险组合的定向测试 |

风险分析用于决定优先级和深度，不代替测试设计技术。技术选择应结合需求形态与风险；不适用的方法可以不选，但需避免机械套用清单。每个 case 应保留 `designBasis`：关联的需求/规则、采用的方法、具体条件/分区/状态路径（适用时）及选择理由。对于来源不足以确定预期行为的场景，记录为待澄清问题或假设并阻止无依据的断言，不自行补造业务规则。AI 可以提出候选及其依据，设计人员负责核对来源与适用性。

每个用例至少明确：

- 关联需求/Jira issue 与具体验收标准或需求条目；
- 用例名称、测试类型、优先级、前置条件、所需数据；
- 有序步骤及每一步可观察、可判定的预期结果；
- 对包含多个可独立判定结果的步骤，可拆成多个结构化检查项；检查项不要求对应独立的 Excel 行或 Gherkin 步骤；
- 预期结果不是“成功”“正常”等不可验证描述；
- 适用的正向、负向、边界、权限、状态迁移及异常路径；
- 自动化候选状态及适合的验证层（UI、API、集成或人工）。

确定性检查阻断：必填值缺失、重复 `case_id`、孤立步骤、无预期结果、引用不存在的需求、无覆盖用例的强制验收标准、缺少设计依据、Excel 与结构化数据摘要不一致、未解决的阻断级评审意见。重复检测和覆盖缺口可先作为评审提示，不能伪装成完整的业务判断。

AI 可以建议场景、边界和评审问题；评审结果应区分 `ERROR`（阻断）与 `WARNING`（需要人工决定）。通过门禁不等同于业务批准，最终批准由受保护分支上的指定 reviewer/PR 规则完成。

### 4.2 生命周期

```text
DRAFT → IN_REVIEW → CHANGES_REQUESTED → DRAFT
                  └→ APPROVED → PUBLISHED
```

- `DRAFT`：可编辑，可生成预览；不得同步 Jira 正式测试项或生成可发布脚本。
- `IN_REVIEW`：结构校验通过，冻结该次评审提交；修改必须产生新提交并重新评审。
- `CHANGES_REQUESTED`：记录评审意见，修订后重新提交。
- `APPROVED`：需求/覆盖/用例在指定 Git commit 上批准，基线不可变。
- `PUBLISHED`：该批准版本的 Excel 已交付/上传 Jira，或通过受控适配器同步；记录发布方式、工作簿摘要和各 `case_id` 对应的 Jira key。导出文件本身不等于已上传，上传也不隐含用例审批。

批准记录以 Git PR review/受保护分支为首选事实，`review.md` 记录摘要、决议和 PR/commit 链接。不要只在 Excel 单元格内记录“已批准”，因为它无法可靠保证身份、权限与历史完整性。

## 5. Excel 交付契约

默认生成 `.xlsx`，UTF-8 文本内容，稳定 sheet 名、列名和排序；同一份输入应生成语义一致的工作簿。首期只支持从批准的结构化数据**单向导出**；需要 Excel 回导时，另做显式 `import-xlsx`，校验后生成差异和新草稿，绝不直接覆盖批准基线。

建议工作簿包含：

| Sheet | 粒度 | 主要字段 |
|---|---|---|
| `Cases` | 每个用例一行 | `requirement_id`, `requirement_version`, `case_id`, `case_name`, `case_type`, `priority`, `precondition`, `test_data_ref`, `automation_status`, `review_status` |
| `Steps` | 每个步骤一行 | `requirement_id`, `case_id`, `case_name`, `step_no`, **`step`**, **`expect_result`**, `test_data_ref` |
| `Traceability` | 每条追溯关系一行 | `requirement_item_id`, `requirement_text`, `case_id`, `coverage_status` |
| `DesignBasis` | 每个用例/依据一行 | `case_id`, `requirement_item_id`, `technique`, `condition_or_partition`, `rationale` |
| `Review` | 每个评审问题/决议一行 | `finding_id`, `severity`, `case_id`, `comment`, `resolution`, `reviewer`, `decision` |
| `Metadata` | 每个工作簿一份 | `schema_version`, `requirement_version`, `source_sha256`, `cases_sha256`, `generated_at`, `approved_commit`, `workbook_format_version` |

`Steps` 是业务指定的核心交付表，必须包含 `case_name`、`step`、`expect_result`。**每个测试设计步骤单独一行**，不合并单元格、不把多个设计步骤塞进同一格；用 `case_id` 连接用例级信息。该行表示供评审和交换的测试设计粒度，不代表 Feature 中的一个 Gherkin step；一个设计步骤可包含多个检查项，可由多个自动化步骤实现，也可与其他设计步骤一起由一个 Gherkin step 实现。若导出检查项明细，可用稳定 `check_id` 关联对应的 `case_id`/`step_id`，不要把多项断言压成无法追溯的单一值。另建议加筛选、冻结标题行、数据验证下拉（type/priority/status）和长文本换行，不将颜色作为唯一状态表达方式。

Jira 插件字段映射可能不同；XLSX 的稳定内部列名不跟着某个插件改变，适配器负责映射到插件字段。

## 6. Jira 读写与同步设计

### 6.1 读需求

Jira 来源实现只读接口，拉取 issue key、summary、description、验收标准、自定义字段、状态、版本信息及更新时间；**先经 `SensitiveDataSanitizer` 脱敏**（正文/自定义字段/评论/附件按 §2.3 处理），再将规范化内容快照到 `requirement.md`，记录剥离凭据后的 issue URL、获取时间和对脱敏内容计算的 SHA-256。无法脱敏的附件不落盘。Jira 更新后提示基线过期，不静默覆盖本地已评审需求；必须显式 fetch、查看 diff，再由用户决定建立新需求版本。

### 6.2 批准 Excel 发布 Jira：人工上传或 API 导入

从已批准 baseline 导出带 `case_id` 和内容摘要的 Excel，并按部署条件选择以下任一方式发布：

1. **人工上传**：测试负责人确认工作簿摘要与批准版本一致，在 Jira/测试管理插件界面手动导入或上传；再根据 Jira 创建结果逐项登记 Jira issue key/number。
2. **API 导入**：仅当目标 Jira/测试管理插件提供受支持的 XLSX 导入接口，或提供可映射该工作簿内容的测试用例导入 API 时使用。调用方提交批准版本及摘要，通过响应/导入结果文件获取每个 case 的 Jira key/number；如果 API 只返回异步任务 ID，则等待并核对最终导入结果，不把“请求已接受”当作创建成功。

如果插件无法保存或返回 `case_id`，必须基于本次上传工作簿中的稳定顺序/批次结果人工核对并建立映射；不能仅按名称自动匹配。若 API 无法可靠地将每条结果对应到输入 case，应将未能确认的项标记为待核对，而不是猜测映射。上传前对**工作簿本身**再跑一次凭据扫描与摘要校验（导出时脱敏过不代表中途未被改动）；Jira API 返回的失败明细可能回显请求内容，按 §2.3 脱敏后再写入台账。

映射至少记录 `setId`、`baselineId`、`caseId`、`caseRevision`、`casesSha256`（或该 case 的内容摘要）、Jira instance/project、`jiraIssueKey`/URL、上传方式（`MANUAL`/`API`）、上传批次/时间及操作记录引用。一个 case 在多个项目/批次产生多个 Jira 项时保留多条历史映射并标明有效关系，不覆盖旧记录。人工上传后回记 Jira key 与 API 导入后的结果核对都是发布闭环的一部分；未能核对的项标记为待确认/失败，不得把整批显示为成功。

台账可按上传批次记录工作簿整体摘要，并逐项记录创建结果，例如：

```yaml
schemaVersion: 1
uploads:
  - uploadId: JIRA-UPLOAD-2026-0042
    setId: payment.transfer
    baselineId: B0002
    workbookSha256: "<批准工作簿摘要>"
    uploadedAt: "2026-12-06T09:30:00Z"
    cases:
      - caseId: PAY-123-C001
        caseRevision: 3
        contentSha256: "<用例摘要>"
        jiraInstance: dbb-jira
        project: PAY
        jiraIssueKey: PAY-456
        status: LINKED
      - caseId: PAY-123-C002
        contentSha256: "<用例摘要>"
        status: PENDING_RECONCILIATION
```

后续基线变更时，只有经过新的评审批准并导出的工作簿才可再次上传；根据 `case_id` 和内容摘要识别新增、更新候选或未变化项。若 Jira 侧手工编辑导致差异，需人工判断，不静默覆盖。Jira 插件字段映射及批量导入能力依部署而异，落地前验证其导入模板/API、更新语义、幂等能力与结果导出能力。API 调用需使用最小权限凭据，具备 dry-run（若接口支持）或等效的预检查、超时/限速处理、部分失败明细及安全重试策略；重试不能导致重复创建。若接口不支持幂等键或可靠查询，应将不确定结果转人工核对后再重试。

### 6.3 可选 Jira 自动同步适配器

Jira 本体是否具备 Test/Test Step 对象取决于安装的测试管理插件。设计采用两层 SPI：

```text
JiraIssueSource       拉取需求（Jira Cloud / Data Center）
TestManagementSink    创建/更新测试项及执行结果（Xray / Zephyr / 自定义）
```

核心领域模型不依赖 Atlassian SDK；首个部署前必须选定 Jira Cloud 或 Data Center、Xray/Zephyr 产品及版本、目标 issue type 和字段映射，然后提供相应 adapter。不得假设 Jira 原生接口等同于测试管理插件 API。

若后续实现自动同步，每次同步必须支持：

1. **dry-run**：显示新增/更新/跳过/冲突列表，不写 Jira；
2. **幂等 upsert**：按内部 `case_id`（写入 Jira 自定义 external-id 字段，或受控映射表）查找目标，禁止仅按名称匹配；
3. **批准校验**：只允许同步已批准 commit 对应的用例摘要；
4. **差异/冲突检测**：若 Jira 项目在仓库基线之外被手工修改，报告冲突并要求人工决策，不静默覆盖；
5. **限速与部分失败**：逐条记录结果、重试安全的错误；整体结果标明部分成功，支持继续同步；
6. **追踪记录**：`jira-sync.json` 保存 connector/product、外部 test key/ID、同步版本、内容摘要、同步时间、结果与操作 runId、操作者与批准 commit；不保存凭据、`ENC()` 密文或不必要的个人信息，失败明细按 §2.3 出口 allow-list 脱敏；
7. **最小权限**：读与写凭据分离，读取需求默认只读；写入必须使用最小授权的**服务账号**（禁止个人 token，含凭据轮换与吊销约定），并通过审批门禁。凭据由 secrets store / 环境变量注入，不落命令行、台账与日志。

无论采用手动还是 API 导入，都不自动修改 Jira 需求状态、不自动关闭缺陷、不自动批准用例。API 导入凭据及权限按目标插件能力配置；不具备可靠授权、审计和结果关联能力时，使用人工上传。执行结果回写作为后续独立能力评估。

## 7. 自动化与结果追溯

批准用例到自动化脚本的映射必须保留稳定 ID。Excel 是测试设计/评审格式，Feature 是自动化执行格式；两者的步骤数、顺序、措辞和粒度可以不同，不能按行号、名称或步骤数量推断对应关系。

```text
Jira requirement key
  → requirement version / acceptance criterion
  → case_id
  → Gherkin @caseId 或明确的 scenario metadata
  → 可选的 case step/check 到 Gherkin step/assertion 显式映射
  → runId / scenarioId
  → 报告、截图、trace、API 证据
  → Jira test execution/result
```

`automation-links.yaml` 应按稳定的 `case_id`/`step_id`/`check_id` 与 Feature URI、scenario 身份及必要的 Gherkin step/assertion 位置维护映射；位置变化时随代码变更更新，不能把易变行号作为唯一身份。一个 Excel 设计步骤可映射到多个 Gherkin steps；一个 Gherkin step 也可以验证该步骤中的多个字段/检查项，或实现多个设计步骤的组合。应让 Gherkin 表达自然、可复用的业务行为，不为了匹配 Excel 行而拆分或合并步骤；多字段验证仍须在实现或映射中保留各检查项的可判定结果。默认每个可独立追踪的 `case_id` 对应独立 scenario；若有意让一个 scenario 覆盖多个用例，必须显式记录关联，并确保报告/Jira 结果不会伪装成各用例分别执行。

现有 `pw gen` 从需求文本直接生成脚本的路径应演进为：从批准的结构化用例生成或辅助生成脚本；生成结果允许针对自动化可读性调整 Feature/Gherkin 组织，但须保留 `case_id`、需求版本标签及所需的显式映射。执行结果回写 Jira 必须引用测试管理插件中的 execution/run 对象，并包含报告链接及结果摘要。只回写经脱敏的状态和链接，不把凭据、完整敏感 payload 或不受控日志上传 Jira。

“生成脚本成功”“Maven 测试通过”“Jira 测试项同步成功”是三个独立状态，不得合并成一个成功标记。

## 8. 建议架构与职责

建议新增可选模块，隔离领域模型、文件产物和外部系统：

| 部件 | 职责 |
|---|---|
| `pw-test-design`（建议） | Case/Step/Coverage/Review 模型、schema 版本、确定性校验、XLSX 生成与导入差异；无 Jira 网络访问。XLSX 库（如 Apache POI）只放在此模块。**导出前调用 `SensitiveDataSanitizer` 与凭据扫描**，不内置第二套脱敏规则。 |
| Jira integration adapter（建议独立模块/可选实现） | 实现 `JiraIssueSource`、`TestManagementSink`；按 Cloud/DC 与 Xray/Zephyr 组合提供插件化实现；凭据从环境变量/企业 Secret Store 取，读写账号分离。**读侧先脱敏再落盘，写侧只发送 §2.3 allow-list 字段。** |
| `pw-agent-analysis` | 可选的需求分析、场景候选与评审建议；输出草稿，不持有审批权。 |
| `pw-cli` | 组合命令、参数验证、run manifest、退出码、dry-run 和产物位置；不实现测试设计规则或 Jira 协议。 |
| 业务仓库 | 保存需求快照、结构化用例、审批关联、工作簿和脚本；Git 提供完整历史。 |
| 未来测试管理平台 | 通过 Git/Jira API 或 webhook 建立只读索引；之后再按治理要求评估写操作，不另建竞争的事实来源。 |

依赖原则：`pw-core` 不增加 Jira/Excel 依赖；模块缺失时，基础 UI/API 测试框架仍可正常构建。Jira adapter 不与浏览器生命周期耦合。MCP 首期可只提供需求分析/草稿设计入口；正式审批通过 Git/受保护流程管理，批准用例可由授权用户手动上传，或通过可选的 Jira/测试管理插件导入 API 上传，后者需独立适配器及明确身份、权限与审计。

## 9. CLI 工作流（建议接口，尚未实现）

命令名可在实施时按现有 CLI 约定调整，语义建议如下：

```text
pw jira fetch --issue PAY-123 --module <business-repo>
pw cases design --function payment --version v1 --from-jira PAY-123
pw cases validate --function payment --version v1
pw cases export-xlsx --function payment --version v1 --output <path>
pw cases review --function payment --version v1 --report
pw cases record-jira-links --function payment --version v1 --workbook <approved.xlsx> --mapping <jira-keys.csv>
pw jira upload-cases --function payment --version v1 --workbook <approved.xlsx> --dry-run
pw gen --function payment --version v1 --from-approved-cases
pw run --module <business-repo>
pw jira sync-results --run-id <runId> --dry-run
```

`record-jira-links` 用于将人工上传结果录入/校验到本地台账；`jira upload-cases` 是可选的 API 导入命令，仅在已选插件提供受支持的接口、完成授权和配置后可用。其 dry-run、逐 case 结果和 Jira key 回记必须沿用 6.2 的约束；该命令不代表存在通用 Jira API，也不意味着自动执行结果回写。

期望退出语义沿用 CLI：用法错误、输入/认证不可用、校验/冲突失败、环境未就绪必须明确区分。每个流程写入机器可读 manifest，记录输入摘要、阶段状态、产物、外部副作用 ID；失败阶段必须是 `failed` 或 `blocked`，不得以空结果伪装成功。

## 10. Skills 与工具的职责边界

Skill 负责**工作方法与质量标准**，工具负责**可验证的 IO 和确定性执行**：

- Jira 需求分析 Skill：指导拉取、快照、澄清问题和需求覆盖分析；不能自行伪造 Jira 数据。
- 测试设计 Skill：先分解需求与验收标准，再按适用的等价类、边界值、决策表、状态迁移、流程场景或组合测试等方法产出结构化草稿、覆盖关系和设计依据；对需求未定义行为提出澄清问题，不得臆造；不能批准。
- 用例评审 Skill：运行 validator，审查步骤/预期/覆盖缺口并报告问题；不能代替业务 reviewer。
- Excel/Jira 发布 Skill：确认工作簿摘要对应已批准版本；按目标插件能力由授权用户手动上传或通过受控导入 API 发布，并将每个 `case_id` 与 Jira key 核对回记；API 发布须执行适用的预检查、权限和审计控制。
- 自动化与诊断 Skill：从批准用例生成、运行、追踪证据，并将结果明确分为通过/失败/阻塞。

任何能实际读写 Jira 的 Skill 都必须依赖受控 adapter 的身份校验、权限、审计和审批，不把“提示词要求谨慎”当作安全控制。

## 11. 分阶段交付路线

| 阶段 | 交付 | 验收重点 |
|---|---|---|
| 0. 决策与契约 | 确认 Jira Cloud/DC、测试插件、issue/field 映射、用例 schema、业务仓库布局 | 数据模型和稳定 ID 经业务、测试、平台方确认 |
| 1. 仓库内设计闭环 | 结构化用例、覆盖矩阵、确定性校验、review 状态/PR 规则、Excel 单向导出 | 无 Jira 凭据也能设计、审查、生成并版本化工作簿 |
| 2. Jira 需求只读接入 | Jira fetch adapter、需求快照、差异提示 | 拉取可复现、刷新不覆盖本地修改、权限只读 |
| 3. 批准 Excel 发布 Jira | 验证 Jira 插件手动导入模板；如支持则实现受控 API 导入；维护 Jira key 与 case_id 映射台账 | 每个创建项可追溯到批准 baseline 和用例摘要；未核对项明确标记，不误报成功；API 重试不重复创建 |
| 4. 自动化关联 | case_id 到 Feature/报告/Jira execution 的追溯和结果同步 | 能从 Jira 用例追到源码、run、报告与证据 |
| 5. 管理平台 | Git/Jira webhook 索引、版本 diff、覆盖/评审/执行历史视图 | 平台是可重建的查询投影，Git/Jira 原事实仍可独立恢复 |

## 12. 首期验收标准

首期 Jira 用例发布不要求 Jira 写接口或自动同步，也不建设平台；默认由授权用户手动上传并回记编号；如果目标插件已提供受支持的导入 API，也可选用 API 上传并核对返回编号。需求只读接入可按阶段选择是否依赖 Jira 读取接口：

1. 业务仓库可按功能和版本保存需求快照、结构化 cases、coverage、review 与 manifest。
2. case/step 有稳定 ID；每个测试设计 step 一行导出，Excel 至少含 `case_name`、`step`、`expect_result`；不要求与 Feature/Gherkin step 一一对应；每个 case 有可追溯的需求来源和设计依据。
3. Schema/必填项/重复 ID/需求引用/无预期结果等确定性错误可阻止批准导出。
4. Excel 与 YAML 可通过摘要对应到同一版本；从 XLSX 导入不会静默覆盖或更改已批准基线。
5. 草稿、待评审、变更请求和批准状态可区分；脚本生成受批准状态约束。
6. 仓库不含 Jira token、密码、`ENC()` 密文或真实敏感数据；L3/L4 数据按 §2.1 分级表处置，凭据扫描与脱敏 canary 测试在提交前门禁中**实际执行并可证伪**（不是人工声明）；用 Git diff 可解释版本变化。
7. 产物格式有版本号和迁移策略，为后续 Jira adapter、MCP Skill 和管理平台提供稳定契约。
8. 经评审批准的 Excel 可由授权用户手动上传 Jira，或在插件提供受支持 API 时通过 API 上传；Jira key 按 `case_id` 回记并绑定到准确的 baseline/内容摘要，不能因上传而修改已批准快照；API 的不确定结果和部分失败必须显式处理。

## 13. 实施前需确认的决策

本方案不假设 Jira 插件或部署形态。开始 Jira 集成前需要业务方确认：

1. Jira 是 Cloud 还是 Data Center？目标项目和认证方式是什么？
2. 测试管理采用 Xray、Zephyr（需明确产品/版本）还是自定义 Test issue？
3. Jira 的验收标准存于 description、专用字段还是插件对象？测试用例/步骤及多字段检查项要映射到哪些字段？
4. Jira 测试用例是否允许按 `case_id` 写自定义字段？若不允许，外部映射由哪里托管？
5. 谁能批准用例版本、谁有 Jira 写权限，批准以 PR review 还是企业审批系统为准？写权限是否用独立服务账号（禁止个人 token）？
6. 业务仓库是单仓库还是每个业务团队独立仓库？仓库的分支保护、保留周期及未来平台读取权限是什么？
7. 测试执行结果希望回写到哪个 Jira execution 对象，哪些状态和报告链接允许外发？
8. 数据分级（§2.1）由谁定义与维护？业务专属敏感字段清单（`sensitive.data.extra.*`）由谁审批？凭据轮换与吊销的责任人和周期是什么？

这些是 Jira adapter 与权限设计的必要输入；仓库内测试设计模型、Excel 格式和版本化闭环可以先行，不必等待平台或 Jira 写接口。
