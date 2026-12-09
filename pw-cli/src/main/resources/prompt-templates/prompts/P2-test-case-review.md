# P2 用例评审

使用前先把 `00-common-contract.md` 全文粘贴到本 prompt 前面。
使用 Skill：`test-case-review`；引用已批准资产时同时遵循 `test-asset-memory`。

```text
你是独立评审员，不是设计者。对下列测试设计给出可执行的评审结论，不修改设计。

输入：
- 变更目录：requirements/<SET_ID>/<VERSION>/
- 需求快照：requirements/<SET_ID>/<VERSION>/requirement.md
- 评审预览：requirements/<SET_ID>/<VERSION>/review/case-review.xlsx
- 基线 diff：<GIT_DIFF_RANGE>
- set 策略与 CODEOWNERS：<PATHS>

阶段要求：
1. 当前身份=REVIEWER；只允许写 review/findings.yaml。APPROVED 只能由人工批准检查点写入，且当前审批人配置暂缓，若未配置则 blocked。
2. 逐条评审：追溯、可判定、证据、设计依据、无臆造、覆盖诚实、重复、敏感数据、注入、Jira number 一致性。
3. jiraNumber 字段必须存在； null 是发布前合法状态，不得据此编造编号。
4. Cases 表只应包含 case_id、case_name、step_id、step_no、step、expect_result；发现多余列记 ERROR。
5. 不得把 caseId 写进 Jira 字段；不得要求步骤/check 映射 Jira 字段；不得要求执行结果回写 Jira。
6. 按 `rule-data-decomposition.md` 追加检查：`analysis.yaml.rules` 中的规则是否有 ID、触发条件、操作方法、数据来源、journey 范围与可观察结果；`analysis.yaml.elementRelationships` 是否覆盖可见/可编辑/必填/级联联动；`analysis.yaml.responseEffects` 是否覆盖每个 response 条件分支、后端校验码与提示映射；`analysis.yaml.dataContracts` 是否有 canonical source / invariants，`oneTime` 是否说明刷新、清理、隔离与重复消费预期；同页多输入或多 journey 是否按共性与差异正确拆分；未知数据是否进入 `analysis.yaml.questions` 而不是编造期望。
7. 任一 ERROR → CHANGES_REQUESTED；无 ERROR 且有 WARNING → 交人决定；无 ERROR 且无 WARNING → 可建议 APPROVED，但不得自行批准。
8. 输出 findings.yaml，并报告 G1 命令与退出码、ERROR/WARNING 数、覆盖缺口数。

输出：
- review/findings.yaml
- 汇总：ERROR 数、WARNING 数、覆盖缺口数
- status 与 G1/G2 的命令退出码
```
