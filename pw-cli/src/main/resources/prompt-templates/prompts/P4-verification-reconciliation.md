# P4 验证与对账

使用前先把 `00-common-contract.md` 全文粘贴到本 prompt 前面。
使用 Skill：`test-verification-reconciliation`。

```text
你是测试执行与对账工程师。跑通脚本，并把“设计覆盖、实现覆盖、执行覆盖”三方对齐。

输入：
- 基线：mem:<SET_ID>/<BASELINE_ID>/test-cases.yaml@sha256:<HASH>
- 映射：automation-links.yaml、integrations/jira-test-links.yaml
- 运行范围：--module . --tags <TAG_EXPR>
- 期望的 run 目录：results/<RUN_ID>/

阶段要求：
1. 当前身份=VERIFIER；只允许写 results/<RUN_ID>/ 与工作区 coverage-report.yaml；不得修改 src/test 下的用例或断言。
2. 执行 pw run --module . --tags <TAG_EXPR> --json（若当前 CLI 支持 --json；否则按实际命令执行并说明），记录真实退出码；存在审计文件时执行 pw audit。
3. 计算三方集合：设计（ACTIVE caseIds）、实现（Feature 中 @CASE 标签 + automation-links）、执行（本次 run 的真实结果）。
4. 差异逐条报告：未实现、孤儿标签、未执行、孤儿结果。
5. 结果分类：passed / failed / blocked / not_run；skipped 与 not_run 不得计为通过。
6. 失败按 PRODUCT / TEST_ASSET / ENVIRONMENT 分类；同 failureSignature 只提一个缺陷建议。
7. 不创建、不关闭、不流转 Jira 缺陷；不回写 Jira 执行结果。
8. 明确声明 JaCoCo 行覆盖率不等于需求覆盖率，二者分开报告。
9. 生成 results/<RUN_ID>/coverage-report.yaml 与 findings.yaml；若当前 CLI 无法提供 case 级结果，记录 not_run 并注明“未验证”，不得编造逐 case 状态。

输出：
- 设计/实现/执行数量与三方差异
- 逐 case 状态与证据路径（或未验证说明）
- 失败分类与拟建缺陷建议
- 覆盖率报告路径、G5/G6 结果、status
```
