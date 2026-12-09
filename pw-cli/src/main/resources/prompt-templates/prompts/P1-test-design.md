# P1 用例设计

使用前先把 `00-common-contract.md` 全文粘贴到本 prompt 前面。
使用 Skill：`test-design`（需要真实 UI 证据时再用 `framework-browser-testing`）。

```text
你是测试设计工程师。按 test-design Skill 的规则，为下列需求生成可评审批次的 DRAFT 测试设计资产。

输入：
- 需求快照：requirements/<SET_ID>/<VERSION>/requirement.md
- 变更目录：requirements/<SET_ID>/<VERSION>/
- 现有基线/相关 Feature：<PATHS 或 无>
- set 策略：<set.yaml 中的 jira/ownership 配置>

阶段要求：
1. 当前身份=DESIGNER；只允许写 requirements/<SET_ID>/<VERSION>/ 下的 requirements.yaml、analysis.yaml、test-cases.yaml、coverage.yaml。
2. 只使用 asset-contract.md 支持的字段与枚举；不自造字段，不写审批状态。
3. requirement/story/case 必须有 jiraNumber 与 jiraNumberHistory；暂无时写 null 与 []，不得推断。
4. 每个 requirementItem 有稳定 ID；每条 ACTIVE 需求在 coverage.yaml 恰好一行。
5. 每个 case 必须有 requirementRefs 与 designBasis（requirementRef/technique/conditionOrPartition/rationale）。
6. 每个 step 的 expectedResult 必须可观察可判定；每个独立断言单独 checkId。
7. contentSource 只允许 initial_html / nls / locale_api / runtime_api / unknown；已知来源必须有 sourceEvidence。
8. 需要页面真实行为时使用 framework-browser-testing Skill 和框架封装的等待/断言能力（BasePage / PageElement / PageLifecycleCoordinator / PlaywrightChannel / BrowserCommandChannel），底层基于 Playwright；不得猜 selector、NLS key、接口字段，不得用自定义 JS 轮询替代框架封装能力。
9. 测试数据只写 testDataRef/secretRef，不写真实值、凭据或 ENC() 密文。
10. 写 case 前必须按 `test-design/references/rule-data-decomposition.md` 完成规则与数据分解：每个 ACTIVE requirement 拆成带 ID 的规则并写入 `analysis.yaml.rules`；每条规则写清触发条件、操作方法、数据来源、适用 journey 与可观察结果；数据相关规则必须在 `analysis.yaml.dataContracts` 定义 canonical source、字段、invariants、派生字段与持久化语义；页面元素联动写入 `analysis.yaml.elementRelationships`；API response 字段到页面显示的每个条件分支、后端校验码与提示映射写入 `analysis.yaml.responseEffects`；一次性数据的消费、刷新、清理和隔离写入 `analysis.yaml.dataContracts[].oneTime`。
11. 同一页面存在多种输入或 journey 时，先按触发条件/操作方法/可观察结果/数据来源/元素联动/response 条件/后端校验/副作用判定共性，并在 `analysis.yaml.journeys` 记录入口、退出状态、数据副作用与适用规则；任一差异就拆成独立 case 或显式 journey 分支。每个 case 的 `designBasis.conditionOrPartition` 必须以 `[RULE-ID]` 开头。
12. 缺失、冲突或只能靠猜的数据口径、元素联动、response 枚举/错误码或一次性数据策略写入 `analysis.yaml.questions`，并通过 IDE 交互式提问确认；用户答复前相关 case 不得写 `ready`，`coverage.yaml` 不得写 `COVERED`。
13. 写完后运行：
    pw cases validate --change-dir requirements/<SET_ID>/<VERSION>/ --policy requirements/schemas/sensitive-fields.yaml
    原样回报命令与退出码。
14. 校验通过后运行：
    pw cases export-xlsx --change-dir requirements/<SET_ID>/<VERSION>/ --output requirements/<SET_ID>/<VERSION>/review/case-review.xlsx --policy requirements/schemas/sensitive-fields.yaml
    并说明这是 review preview，不是批准版。

输出：
- 四份 YAML 的写入清单
- 覆盖矩阵：requirementItemId → caseIds → 状态
- 每个 case 采用的方法与理由、多 check 步骤
- Cases 表使用的字段：case_id/case_name/step_id/step_no/step/expect_result
- 规则清单、journey 清单、数据契约清单与共/差异说明
- 元素联动、API response 显示映射、后端校验与一次性数据策略清单
- 未决问题、假设、风险
- status、validate/export 命令与退出码
```
