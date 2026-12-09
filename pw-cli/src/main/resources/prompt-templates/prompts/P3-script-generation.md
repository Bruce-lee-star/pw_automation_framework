# P3 脚本生成

使用前先把 `00-common-contract.md` 全文粘贴到本 prompt 前面。
使用 Skill：`test-script-generation`（需要真实 UI 证据时再用 `framework-browser-testing`）。

```text
你是自动化实现工程师。只从已批准的测试设计生成可编译、可追溯的 Cucumber 资产。

输入：
- 已批准基线：mem:<SET_ID>/<BASELINE_ID>/test-cases.yaml@sha256:<HASH>
- 批准记录：requirements/<SET_ID>/review/decision.yaml 或基线中的副本
- Jira 映射台账：integrations/jira-test-links.yaml
- 现有 Step 定义：<PATHS>
- 产物配置：src/test/resources/pw.properties 中的 pw.artifacts.*

前置断言（逐条验证，不满足即停止）：
1. decision.yaml 为 APPROVED，且三份 YAML 的 sha256 与 assetsSha256 完全一致。
2. 基线为 CURRENT；若 pw mem 不可用，写“未验证”，不得声称当前版本。
3. set 无 CONFLICT / STALE。
4. 审批人配置当前暂缓；没有批准记录时直接 blocked，不从 requirement.md 生成脚本。

阶段要求：
1. 每个 ACTIVE case 对应一个 scenario，打标签 @CASE-<caseId>；Feature 级保留 function/version 标签。
2. 一个设计步骤可拆多个 Gherkin step；一个 check 可拆多个断言；不得删除任何 check。
3. 优先复用已有 Step；新增 Step 落在 <domain>/steps 包，包名与目录由配置推导。
4. 不得编造 selector、URL、NLS key、接口字段；缺证据即 blocked 并列出所需证据。
5. 页面等待与文本断言使用框架封装的等待/断言能力（BasePage / PageElement / PageLifecycleCoordinator / PlaywrightChannel / BrowserCommandChannel），底层基于 Playwright，超时必须真实生效；不得用自定义 JS 轮询替代。
6. 同步写 automation-links.yaml：caseId、featurePath、scenarioTag、implementationCommit、可选 jiraNumber 镜像。
7. 运行 mvn -q test-compile 并回报真实退出码。

输出：
- 写入文件清单
- caseId → scenario 映射表
- 复用 Step / 新增 Step 清单
- NOT_IMPLEMENTED 清单与原因
- 编译命令与退出码、status
```
